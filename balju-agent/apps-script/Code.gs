/**
 * 소백산(드림푸드) 발주에이전트 - 시트 웹앱 (v2)
 * 설치/갱신: 구글시트 > 확장 프로그램 > Apps Script 에 이 파일 전체를 붙여넣고 저장 →
 *            배포 > 배포 관리 > ✏️ > 버전: 새 버전 > 배포  (주소는 그대로 유지)
 *
 * 조회(GET)                                  등록/변경(POST, JSON 본문)
 *  history    시트1 발주 이력                   enqueue        {recipient,message,items}  Claude 발주 대기열 등록
 *  recommend  오늘 발주 추천                    ordered        {items:[{name,line}], skipped:[name]}  앱에서 바로 발주한 결과 기록
 *  queue      대기열 최근 20건                  skip           {names:[...]}  재고 있음 → 며칠 보류
 *  pending    발송 대기 중                      saveSuppliers  {suppliers:[{name,phone}]}
 *  sent&id    대기 발주 발송완료 + 기록         log            {name,phone,message}  기타 발주처 문자 기록
 *  cancel&id  대기 취소                        seedItems      {items:[{name,aliases}], force}  품목사전 채우기
 *  suppliers  발주처 목록                       upload         {name,base64}  드라이브 업로드
 */
// ── 접속 비밀번호(토큰) ─────────────────────────────────────────────
// 코드에 적지 않고 '스크립트 속성'에 보관합니다 (저장소가 공개돼도 안전).
// 처음 한 번만: 위쪽 함수 고르는 칸에서 makeNewToken 을 고르고 ▷실행 →
//   아래 '실행 로그'에 나온 새 토큰을 복사해 직원 앱 > 발주 > ⚙ 발주 설정 > 토큰 칸에 붙여넣기.
// 다시 실행하면 토큰이 바뀌고 예전 토큰은 바로 못 쓰게 됩니다.
function makeNewToken() {
  const t = Utilities.getUuid().replace(/-/g, '') + Utilities.getUuid().replace(/-/g, '').slice(0, 8);
  PropertiesService.getScriptProperties().setProperty('TOKEN', t);
  Logger.log('새 토큰: ' + t);
  return t;
}
function token_() { return PropertiesService.getScriptProperties().getProperty('TOKEN') || ''; }
const HISTORY_SHEET = '시트1';
const DASHBOARD_SHEET = '발주관리';
const QUEUE_SHEET = '발송대기';
const ITEMS_SHEET = '품목사전';
const SNOOZE_SHEET = '보류';
const SUPPLIER_SHEET = '발주처';
const OTHER_SHEET = '기타발주내역';
const QUEUE_HEADER = ['ID', '등록시각', '받는번호', '문자내용', '품목(JSON)', '상태', '발송시각'];

// 분석 파라미터
const P = {
  recentDays: 180,       // 주기는 최근 180일 발주 간격으로 계산
  recentIntervals: 6,    // 그중 최근 6개 간격의 중앙값
  activeDays: 120,       // 120일 넘게 안 시킨 품목은 추천 대상에서 제외 (작년 이맘때 품목이면 '계절 품목'으로 안내)
  seasonWindow: 21,      // 작년 오늘 ±21일
  dueRatio: 0.85,        // 경과일/주기 ≥ 0.85 → 추천
  upcomingRatio: 0.6,    // 0.6~0.85 → 곧 필요
  staleMultiplier: 2.2,  // 주기의 2.2배 넘게 안 시킴 → 계절/중단으로 보고 제외
  quietDayShare: 0.04,   // 내일이 거의 발주 안 하는 요일이면 하루 앞당겨 추천
  passDays: 0,           // [패스] 후 숨기는 날 수 (0 = 오늘만, 내일 다시 추천)
  dormantSkips: 3,       // 추천에서 3번 빠지면 휴면
  dormantOverdue: 7      // 평균 주기보다 7일 이상 지난 상태에서 빠지면 휴면
};

function doGet(e) { return handle_(e, null); }
function doPost(e) { return handle_(e, e.postData && e.postData.contents); }

function handle_(e, body) {
  try {
    const p = e.parameter || {};
    const tk = token_();
    if (!tk) return json_({ ok: false, error: 'no token set: Apps Script 에서 makeNewToken 을 한 번 실행하세요' });
    if (p.token !== tk) return json_({ ok: false, error: 'unauthorized' });
    const d = body ? JSON.parse(body) : {};
    switch (p.action) {
      case 'history': return json_({ ok: true, values: SpreadsheetApp.getActive().getSheetByName(HISTORY_SHEET).getDataRange().getDisplayValues() });
      case 'recommend': { const r = recommend_(); delete r.cycles; return json_(Object.assign({ ok: true }, r)); }
      case 'queue': return json_({ ok: true, queue: readQueue_().slice(-20) });
      case 'pending': return json_({ ok: true, queue: readQueue_().filter(q => q.status === '대기') });
      case 'enqueue': return json_(enqueue_(d));
      case 'sent': return json_(withLock_(() => markSent_(p.id)));
      case 'cancel': return json_(withLock_(() => setStatus_(p.id, '취소')));
      case 'ordered': return json_(withLock_(() => ordered_(d)));
      case 'skip': return json_(withLock_(() => skip_(d.names || [])));
      case 'suppliers': return json_({ ok: true, suppliers: readSuppliers_() });
      case 'saveSuppliers': return json_(withLock_(() => saveSuppliers_(d.suppliers || [])));
      case 'log': return json_(withLock_(() => logOther_(d)));
      case 'seedItems': return json_(withLock_(() => seedItems_(d.items || [], d.force)));
      case 'upload': return json_(uploadFile_(d));
      default: return json_({ ok: false, error: 'unknown action' });
    }
  } catch (err) {
    return json_({ ok: false, error: String(err && err.message || err) });
  }
}

function json_(o) { return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON); }
function now_() { return Utilities.formatDate(new Date(), 'Asia/Seoul', 'yyyy-MM-dd HH:mm'); }
function todayDay_() { return parseDay_(Utilities.formatDate(new Date(), 'Asia/Seoul', 'yyyy-MM-dd')); }
function withLock_(fn) { const l = LockService.getScriptLock(); l.waitLock(20000); try { return fn(); } finally { l.releaseLock(); } }

function sheet_(name, header) {
  const ss = SpreadsheetApp.getActive();
  let sh = ss.getSheetByName(name);
  if (!sh) { sh = ss.insertSheet(name); sh.appendRow(header); sh.setFrozenRows(1); }
  return sh;
}

// ───────────── 날짜 (UTC 일련 일수로 계산) ─────────────

function parseDay_(s) {
  s = String(s).trim();
  if (/^\d{5}$/.test(s)) return Number(s) - 25569; // 시트 날짜 일련번호
  const m = s.match(/(\d{4})\D+(\d{1,2})\D+(\d{1,2})/);
  return m ? Math.round(Date.UTC(+m[1], +m[2] - 1, +m[3]) / 86400000) : null;
}
function isoDay_(n) { const d = new Date(n * 86400000); return d.getUTCFullYear() + '-' + ('0' + (d.getUTCMonth() + 1)).slice(-2) + '-' + ('0' + d.getUTCDate()).slice(-2); }
function shortDay_(n) { const d = new Date(n * 86400000); return (d.getUTCMonth() + 1) + '/' + d.getUTCDate(); }
function sheetDay_(n) { const d = new Date(n * 86400000); return d.getUTCFullYear() + '. ' + (d.getUTCMonth() + 1) + '. ' + d.getUTCDate() + '.'; }

// ───────────── 추천 ─────────────

function recommend_() {
  const values = SpreadsheetApp.getActive().getSheetByName(HISTORY_SHEET).getDataRange().getDisplayValues();
  const items = readItems_();
  if (!items.length) throw new Error('품목사전 시트가 비어 있습니다. PC에서 node seed-items.mjs 를 실행하세요.');
  const dormant = {}, log = readRecLog_();
  Object.keys(log).forEach(k => { if (log[k].dormant) dormant[k] = log[k].reason; });
  return recommendCore_(values, items, readSnoozes_(), todayDay_(), P, dormant);
}

function splitItems_(text) {
  const out = []; let depth = 0, cur = '';
  for (const ch of String(text)) {
    if (ch === '(') depth++;
    if (ch === ')') depth = Math.max(0, depth - 1);
    if (ch === ',' && depth === 0) { if (cur.trim()) out.push(cur.trim()); cur = ''; continue; }
    cur += ch;
  }
  if (cur.trim()) out.push(cur.trim());
  return out;
}

function cleanLine_(s) { return s.replace(/\((조건부|대체[^)]*|없으면[^)]*)\)/g, '').replace(/\s{2,}/g, ' ').trim(); }

function median_(xs) { const s = xs.slice().sort((a, b) => a - b); const m = s.length >> 1; return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2; }

/** 순수 계산 함수 (시트 접근 없음 → PC에서도 시험 가능) */
function recommendCore_(values, items, snoozes, today, P, dormant) {
  dormant = dormant || {};
  const pairs = [], catOf = {};
  items.forEach(it => { catOf[it.name] = it.category || '신선'; it.aliases.forEach(a => pairs.push([a, it.name])); });
  pairs.sort((x, y) => y[0].length - x[0].length);
  const match = e => { for (const [a, n] of pairs) if (e.indexOf(a) >= 0) return n; return null; };

  const rows = [];
  values.forEach(r => { const d = parseDay_(r[0]); if (d != null && r[1] && d <= today) rows.push({ d: d, entries: splitItems_(r[1]) }); });
  rows.sort((a, b) => a.d - b.d);

  const by = {}, unknown = [], dow = [0, 0, 0, 0, 0, 0, 0];
  let dowTotal = 0;
  rows.forEach(r => {
    if (today - r.d <= 365) { dow[(r.d + 4) % 7]++; dowTotal++; }
    r.entries.forEach(e => {
      const n = match(e);
      if (!n) { unknown.push(e); return; }
      const L = by[n] || (by[n] = []);
      if (L.length && L[L.length - 1].d === r.d) return;
      L.push({ d: r.d, line: cleanLine_(e) });
    });
  });
  const tomorrowShare = dowTotal ? dow[(today + 1 + 4) % 7] / dowTotal : 1;
  const lookahead = tomorrowShare < P.quietDayShare ? 1 : 0;

  const active = [], seasonal = [], stale = [], snoozed = [], cycles = {};
  Object.keys(by).forEach(name => {
    const orders = by[name], last = orders[orders.length - 1], since = today - last.d;
    if (since > P.activeDays) {
      const ly = orders.filter(o => Math.abs(o.d - (today - 365)) <= P.seasonWindow);
      if (ly.length) seasonal.push({ name: name, line: ly[ly.length - 1].line, lastYear: shortDay_(ly[ly.length - 1].d), category: catOf[name] });
      return;
    }
    const dates = [];
    orders.forEach(o => { if (dates.length && o.d - dates[dates.length - 1] <= 1) dates[dates.length - 1] = o.d; else dates.push(o.d); });
    const gaps = ds => { const g = []; for (let i = 1; i < ds.length; i++) g.push(ds[i] - ds[i - 1]); return g; };
    const recent = gaps(dates.filter(d => today - d <= P.recentDays));
    const all = gaps(dates);
    let cycle, confidence = 'high';
    if (recent.length >= 2) cycle = median_(recent.slice(-P.recentIntervals));
    else if (recent.length === 1) { cycle = recent[0]; confidence = 'low'; }
    else if (all.length >= 2) { cycle = median_(all.slice(-P.recentIntervals)); confidence = 'low'; }
    else return;
    cycle = Math.max(1, Math.round(cycle * 10) / 10);
    cycles[name] = cycle;

    const freq = {};
    orders.slice(-5).forEach(o => { freq[o.line] = (freq[o.line] || 0) + 1; });
    const top = Math.max.apply(null, Object.keys(freq).map(k => freq[k]));
    const line = freq[last.line] === top ? last.line : Object.keys(freq).filter(k => freq[k] === top).pop();

    if (dormant[name]) { stale.push({ name: name, daysSince: since, line: line, category: catOf[name], reason: dormant[name] }); return; }
    if (snoozes[name] != null && snoozes[name] >= today) { snoozed.push({ name: name, until: shortDay_(snoozes[name]) }); return; }
    if (since > cycle * P.staleMultiplier && since > 30) { stale.push({ name: name, daysSince: since, line: line, category: catOf[name] }); return; }
    active.push({ name: name, line: line, lastDate: shortDay_(last.d), daysSince: since, cycle: cycle, confidence: confidence,
      ratio: (since + lookahead) / cycle, nextDate: shortDay_(last.d + Math.round(cycle)) });
  });

  const status = r => r.ratio >= 1.3 ? '주기 지남' : r.ratio >= 1 ? '오늘쯤' : '곧 필요';
  const pick = r => ({ name: r.name, line: r.line, lastDate: r.lastDate, daysSince: r.daysSince, cycle: r.cycle, status: status(r), confidence: r.confidence, nextDate: r.nextDate, category: catOf[r.name] });
  const due = active.filter(r => r.ratio >= P.dueRatio).sort((a, b) => b.ratio - a.ratio);
  const upcoming = active.filter(r => r.ratio < P.dueRatio && r.ratio >= P.upcomingRatio).sort((a, b) => b.ratio - a.ratio);
  stale.sort((a, b) => a.daysSince - b.daysSince);

  return {
    date: isoDay_(today),
    lastOrder: rows.length ? shortDay_(rows[rows.length - 1].d) : '',
    lookahead: lookahead,
    list: due.map((r, i) => Object.assign({ no: i + 1 }, pick(r))),
    upcoming: upcoming.map(pick),
    seasonal: seasonal,
    stale: stale.filter(s => s.reason || s.daysSince <= 90),
    snoozed: snoozed,
    unknown: unknown.slice(-8),
    cycles: cycles
  };
}

// ───────────── 품목사전 / 보류 ─────────────

function readItems_() {
  const sh = SpreadsheetApp.getActive().getSheetByName(ITEMS_SHEET);
  if (!sh) return [];
  return sh.getDataRange().getDisplayValues().slice(1).filter(r => r[0]).map(r => {
    const aliases = String(r[1] || '').split(',').map(s => s.trim()).filter(Boolean);
    return { name: r[0].trim(), aliases: aliases.length ? aliases : [r[0].trim()], category: String(r[2] || '').trim() === '공산품' ? '공산품' : '신선' };
  });
}

function seedItems_(items, force) {
  const sh = sheet_(ITEMS_SHEET, ['품목명', '별칭 (쉼표로 구분, 시트에 적힌 다양한 표기)', '분류 (신선/공산품)']);
  if (sh.getLastRow() > 1 && !force) return { ok: true, skipped: true, count: sh.getLastRow() - 1 };
  if (sh.getLastRow() > 1) sh.getRange(2, 1, sh.getLastRow() - 1, 3).clearContent();
  const rows = items.map(it => [it.name, (it.aliases || []).join(', '), it.category || '신선']);
  if (rows.length) { sh.getRange(2, 1, rows.length, 3).setNumberFormat('@').setValues(rows); }
  sh.autoResizeColumns(1, 3);
  return { ok: true, count: rows.length };
}

function readSnoozes_() {
  const sh = SpreadsheetApp.getActive().getSheetByName(SNOOZE_SHEET);
  const out = {};
  if (!sh) return out;
  sh.getDataRange().getDisplayValues().slice(1).forEach(r => { const d = parseDay_(r[1]); if (r[0] && d != null) out[r[0]] = d; });
  return out;
}

function writeSnoozes_(map) {
  const sh = sheet_(SNOOZE_SHEET, ['품목', '보류 끝나는 날', '설명']);
  if (sh.getLastRow() > 1) sh.getRange(2, 1, sh.getLastRow() - 1, 3).clearContent();
  const today = todayDay_();
  const rows = Object.keys(map).filter(k => map[k] >= today).map(k => [k, isoDay_(map[k]), '재고 있음 → 이 날까지 추천 안 함']);
  if (rows.length) sh.getRange(2, 1, rows.length, 3).setNumberFormat('@').setValues(rows);
}

/** [패스] 재고 있음: 오늘 하루만 추천에서 숨김 → 내일 다시 추천 (주기에 비례해 길게 숨기지 않음) */
function skip_(names) {
  if (!names.length) return { ok: true, snoozed: [] };
  noteExcluded_(names);   // 숨기기 전에 먼저 기록 (숨긴 뒤엔 '추천 대상 아님'으로 보여 세지 못함)
  const map = readSnoozes_(), today = todayDay_(), out = [];
  names.forEach(n => {
    const days = P.passDays;
    map[n] = today + days;
    out.push({ name: n, until: shortDay_(today + days) });
  });
  writeSnoozes_(map);
  return { ok: true, snoozed: out };
}

// ───────────── 추천기록: 추천됐는데 빠진 품목 → 휴면 ─────────────
// 추천에서 P.dormantSkips 번 빠지거나, 평균 주기보다 P.dormantOverdue 일 이상 지난 상태에서 빠지면
// 당분간 시킬 이유가 없다고 보고 '한동안 안 시킨 품목'으로 보냄. 다시 발주하면 기록 초기화.
const REC_LOG_SHEET = '추천기록';

function readRecLog_() {
  const sh = SpreadsheetApp.getActive().getSheetByName(REC_LOG_SHEET);
  const out = {};
  if (!sh) return out;
  sh.getDataRange().getDisplayValues().slice(1).forEach(r => {
    if (r[0]) out[r[0]] = { count: +r[1] || 0, lastDay: parseDay_(r[2]), dormant: r[3] === '휴면', reason: r[4] || '' };
  });
  return out;
}

function writeRecLog_(map) {
  const sh = sheet_(REC_LOG_SHEET, ['품목', '추천에서 빠진 횟수', '마지막으로 빠진 날', '상태', '이유 (이 줄을 지우면 다시 추천)']);
  if (sh.getLastRow() > 1) sh.getRange(2, 1, sh.getLastRow() - 1, 5).clearContent();
  const rows = Object.keys(map).map(k => [k, String(map[k].count), map[k].lastDay != null ? isoDay_(map[k].lastDay) : '', map[k].dormant ? '휴면' : '', map[k].reason || '']);
  if (rows.length) sh.getRange(2, 1, rows.length, 5).setNumberFormat('@').setValues(rows);
}

/** 추천됐던 품목이 발주에서 빠졌거나 패스됨 (하루 한 번만 셈) */
function noteExcluded_(names) {
  if (!names || !names.length) return;
  const rec = recommend_(), today = todayDay_(), log = readRecLog_();
  const info = {};
  (rec.list || []).concat(rec.upcoming || []).forEach(r => { info[r.name] = r; });
  names.forEach(n => {
    const r = info[n];
    if (!r) return;                                   // 지금 추천 대상이 아니면 세지 않음
    const e = log[n] || { count: 0, lastDay: null, dormant: false, reason: '' };
    if (e.lastDay === today) { log[n] = e; return; }
    e.count++;
    e.lastDay = today;
    const over = Math.round(r.daysSince - r.cycle);
    if (!e.dormant && e.count >= P.dormantSkips) { e.dormant = true; e.reason = '추천 ' + e.count + '회 제외'; }
    else if (!e.dormant && over >= P.dormantOverdue) { e.dormant = true; e.reason = '주기 ' + over + '일 넘겨 제외'; }
    log[n] = e;
  });
  writeRecLog_(log);
}

/** 발주한 품목은 추천기록 초기화 (휴면 해제) */
function resetRecLog_(items) {
  const log = readRecLog_();
  let changed = false;
  Object.keys(log).forEach(k => {
    if (items.some(i => i.name === k || String(i.line).indexOf(k) >= 0)) { delete log[k]; changed = true; }
  });
  if (changed) writeRecLog_(log);
}

// ───────────── 발주 기록 ─────────────

/** 시트1(날짜 | 품목) + 발주관리(품목별 행) 기록 */
function recordOrder_(items) {
  const ss = SpreadsheetApp.getActive();
  const today = todayDay_();
  const hist = ss.getSheetByName(HISTORY_SHEET);
  const cell = hist.getRange(hist.getLastRow() + 1, 1, 1, 2);
  cell.setNumberFormat('@');
  cell.setValues([[sheetDay_(today), items.map(i => i.line).join(', ')]]);

  const dash = ss.getSheetByName(DASHBOARD_SHEET);
  if (dash) {
    const colB = dash.getRange('B1:B').getDisplayValues();
    let lastB = 0; colB.forEach((r, i) => { if (r[0] !== '') lastB = i + 1; });
    const rows = items.map(i => [isoDay_(today), i.name, i.line, '발주완료', '-']);
    dash.getRange(lastB + 1, 2, rows.length, 5).setValues(rows);
  }
  resetRecLog_(items);
}

/** 앱에서 발주한 뒤 호출: 기록 + 발주한 품목 보류 해제. (고르지 않은 추천 품목은 보류하지 않음 → 내일 다시 추천) */
function ordered_(d) {
  const items = (d.items || []).filter(i => i && i.line);
  if (!items.length) return { ok: false, error: 'items 필요' };
  recordOrder_(items);
  const map = readSnoozes_();
  items.forEach(i => delete map[i.name]);
  writeSnoozes_(map);
  const skipped = (d.skipped || []).filter(n => !items.some(i => i.name === n));
  noteExcluded_(skipped);
  return { ok: true, snoozed: [] };
}

// ───────────── Claude 발주 대기열 ─────────────

function queueSheet_() { return sheet_(QUEUE_SHEET, QUEUE_HEADER); }

function readQueue_() {
  const v = queueSheet_().getDataRange().getDisplayValues().slice(1);
  return v.map((r, i) => ({ row: i + 2, id: r[0], createdAt: r[1], recipient: r[2], message: r[3], items: JSON.parse(r[4] || '[]'), status: r[5], sentAt: r[6] }))
    .filter(q => q.id);
}

function enqueue_(d) {
  if (!d.recipient || !d.message || !d.items || !d.items.length) return { ok: false, error: 'recipient/message/items 필요' };
  return withLock_(() => {
    const id = Utilities.formatDate(new Date(), 'Asia/Seoul', 'MMdd-HHmmss');
    queueSheet_().appendRow([id, now_(), "'" + d.recipient, d.message, JSON.stringify(d.items), '대기', '']);
    return { ok: true, id: id };
  });
}

function setStatus_(id, status) {
  const q = readQueue_().find(x => x.id === id);
  if (!q) return { ok: false, error: 'not found' };
  if (q.status !== '대기') return { ok: true, already: q.status };
  queueSheet_().getRange(q.row, 6).setValue(status);
  return { ok: true };
}

function markSent_(id) {
  const q = readQueue_().find(x => x.id === id);
  if (!q) return { ok: false, error: 'not found' };
  if (q.status === '발송완료') return { ok: true, already: true }; // 중복 기록 방지
  queueSheet_().getRange(q.row, 6, 1, 2).setValues([['발송완료', now_()]]);
  recordOrder_(q.items);
  const map = readSnoozes_();
  q.items.forEach(i => delete map[i.name]);
  writeSnoozes_(map);
  return { ok: true };
}

// ───────────── 발주처 / 기타 발주 ─────────────

function readSuppliers_() {
  const sh = SpreadsheetApp.getActive().getSheetByName(SUPPLIER_SHEET);
  if (!sh) return [];
  return sh.getDataRange().getDisplayValues().slice(1).filter(r => r[0] && r[1]).map(r => ({ name: r[0], phone: r[1] }));
}

function saveSuppliers_(list) {
  const sh = sheet_(SUPPLIER_SHEET, ['이름', '전화번호']);
  if (sh.getLastRow() > 1) sh.getRange(2, 1, sh.getLastRow() - 1, 2).clearContent();
  const rows = list.filter(s => s && s.name && s.phone).map(s => [s.name, s.phone]);
  if (rows.length) sh.getRange(2, 1, rows.length, 2).setNumberFormat('@').setValues(rows);
  return { ok: true, count: rows.length };
}

function logOther_(d) {
  if (!d.phone || !d.message) return { ok: false, error: 'phone/message 필요' };
  const sh = sheet_(OTHER_SHEET, ['날짜', '발주처', '전화번호', '문자 내용', '발송시각']);
  const r = sh.getRange(sh.getLastRow() + 1, 1, 1, 5);
  r.setNumberFormat('@');
  r.setValues([[sheetDay_(todayDay_()), d.name || '', d.phone, d.message, now_()]]);
  return { ok: true };
}

// ───────────── 드라이브 업로드 ─────────────

// 처음 한 번 편집기에서 이 함수를 실행해 드라이브 권한을 승인하세요.
function authorizeDrive() { DriveApp.getRootFolder(); }

function uploadFile_(d) {
  if (!d.name || !d.base64) return { ok: false, error: 'name/base64 필요' };
  const it = DriveApp.getFoldersByName('발주에이전트');
  const folder = it.hasNext() ? it.next() : DriveApp.createFolder('발주에이전트');
  const old = folder.getFilesByName(d.name);
  while (old.hasNext()) old.next().setTrashed(true);
  const blob = Utilities.newBlob(Utilities.base64Decode(d.base64), d.mimeType || 'application/vnd.android.package-archive', d.name);
  const f = folder.createFile(blob);
  return { ok: true, url: f.getUrl(), size: f.getSize() };
}
