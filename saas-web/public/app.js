let catalog = { modules: [], addonLte: null };
let currentSession = null;
let currentQuote = null;
let eventSource = null;
let inUpgradeMode = false;
let selectedSet = new Set();

const fmt = (n) => `${Number(n || 0).toLocaleString('ko-KR')}원`;

async function init() {
  const health = await fetch('/api/health').then((r) => r.json());
  catalog.modules = health.modules || [];
  catalog.addonLte = health.addonLte || null;

  const urlCode = new URLSearchParams(window.location.search).get('code');
  if (urlCode) {
    history.replaceState({}, '', '/');
  }
  const savedCode = urlCode || localStorage.getItem('saas_session_code') || '';
  if (savedCode) {
    await attachSessionByCode(savedCode, true);
  }
}

function copyTextSync(text) {
  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.setAttribute('readonly', '');
    ta.style.position = 'fixed';
    ta.style.left = '-9999px';
    ta.style.top = '0';
    document.body.appendChild(ta);
    ta.focus();
    ta.select();
    ta.setSelectionRange(0, text.length);
    const ok = document.execCommand('copy');
    document.body.removeChild(ta);
    return ok;
  } catch {
    return false;
  }
}

async function copyTextSafe(text) {
  if (copyTextSync(text)) return true;
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {}
  return false;
}

function downloadUnifiedApp() {
  if (currentSession && currentSession.licenseKey) {
    const link = `${window.location.origin}/?license=${encodeURIComponent(currentSession.licenseKey)}&code=${encodeURIComponent(currentSession.code)}`;
    const copied = copyTextSync(link);
    const fb = document.getElementById('licenseCopyFeedback');
    if (fb) {
      fb.textContent = copied
        ? `활성화 키(${currentSession.licenseKey}) 복사 완료! 설치 파일을 내려받는 중입니다...`
        : `키를 [📋 복사]한 뒤 설치한 본앱을 열어 주세요.`;
    }
  }
  setTimeout(() => {
    window.location.href = '/downloads/unified-debug.apk';
  }, 150);
}

async function copyPairingLink(silent = false) {
  if (!currentSession) return;
  const link = `${window.location.origin}/?code=${encodeURIComponent(currentSession.code)}`;
  const copied = await copyTextSafe(link);
  const btn = document.getElementById('btnCopyCode');
  const fb = document.getElementById('copyFeedback');
  if (btn && fb) {
    btn.textContent = copied ? '✅ 복사됨!' : '📋 복사';
    fb.textContent = copied
      ? `연결 코드(${currentSession.code})가 클립보드에 복사되었습니다. 이제 포스 선발대 앱을 열어 주세요!`
      : `코드를 길게 눌러 복사해 주세요: ${currentSession.code}`;
    if (!silent) {
      setTimeout(() => {
        if (btn) btn.textContent = '📋 복사';
      }, 2500);
    }
  }
}

async function copyLicenseKey(silent = false) {
  if (!currentSession || !currentSession.licenseKey) return;
  const key = currentSession.licenseKey;
  const link = `${window.location.origin}/?license=${encodeURIComponent(key)}&code=${encodeURIComponent(currentSession.code)}`;
  const copied = await copyTextSafe(link);
  const btn = document.getElementById('btnCopyLicense');
  const fb = document.getElementById('licenseCopyFeedback');
  if (btn && fb) {
    btn.textContent = copied ? '✅ 복사됨' : '📋 복사';
    fb.textContent = copied
      ? `활성화 키(${key})와 연결 주소가 복사되었습니다. 설치한 본앱을 열면 자동 적용됩니다!`
      : `키를 길게 눌러 복사해 주세요: ${key}`;
    if (!silent) {
      setTimeout(() => {
        if (btn) btn.textContent = '📋 복사';
      }, 2500);
    }
  }
}

async function startNewSession() {
  const res = await fetch('/api/sessions', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({}),
  }).then((r) => r.json());
  if (!res.ok) return alert(res.error || '세션 생성 실패');
  inUpgradeMode = false;
  setActiveSession(res.session);
}

async function joinExistingSession() {
  const raw = document.getElementById('joinCodeInput').value.trim();
  if (!raw) return alert('연결 코드를 입력해 주세요.');
  const m = raw.toUpperCase().match(/CD-[A-Z0-9]{4,8}/);
  const code = m ? m[0] : raw.toUpperCase();
  await attachSessionByCode(code, false);
}

async function attachSessionByCode(code, silent) {
  const res = await fetch(`/api/sessions/${encodeURIComponent(code)}`).then((r) => r.json());
  if (!res.ok) {
    if (!silent) alert(res.error || '세션을 찾지 못했습니다.');
    localStorage.removeItem('saas_session_code');
    return;
  }
  setActiveSession(res.session);
}

function resetToHome() {
  if (eventSource) {
    eventSource.close();
    eventSource = null;
  }
  currentSession = null;
  inUpgradeMode = false;
  localStorage.removeItem('saas_session_code');
  history.replaceState({}, '', '/');
  document.getElementById('sessionPill').classList.add('hidden');
  document.getElementById('startBox').classList.remove('hidden');
  document.getElementById('waitingBox').classList.add('hidden');
  showStep(1);
}

function setActiveSession(session) {
  currentSession = session;
  localStorage.setItem('saas_session_code', session.code);
  history.replaceState({}, '', '/');

  document.getElementById('sessionPill').classList.remove('hidden');
  document.getElementById('topCode').textContent = session.code;
  document.getElementById('waitingCode').textContent = session.code;
  document.getElementById('startBox').classList.add('hidden');
  document.getElementById('waitingBox').classList.remove('hidden');

  connectSse(session.code);
  renderSession();
}

function connectSse(code) {
  if (eventSource) eventSource.close();
  eventSource = new EventSource(`/api/sessions/${encodeURIComponent(code)}/events`);
  eventSource.addEventListener('session_updated', (ev) => {
    try {
      const updated = JSON.parse(ev.data);
      if (!updated.licenseKey && currentSession?.code === updated.code && currentSession.licenseKey) {
        updated.licenseKey = currentSession.licenseKey;
        updated.licenseProtected = false;
      }
      currentSession = updated;
      renderSession();
    } catch {}
  });
}

function showStep(stepNum) {
  ['viewStep1', 'viewStep2', 'viewStep3'].forEach((id, idx) => {
    document.getElementById(id).classList.toggle('hidden', idx + 1 !== stepNum);
  });
  document.querySelectorAll('#stepper .step').forEach((el) => {
    const n = Number(el.dataset.step);
    el.classList.toggle('active', n === stepNum);
    el.classList.toggle('done', n < stepNum);
  });
}

function renderSession() {
  if (!currentSession) {
    showStep(1);
    return;
  }
  const s = currentSession;
  if (s.status === 'WAITING_SCAN' || !s.report) {
    showStep(1);
    return;
  }
  if ((s.status === 'PAID' || s.status === 'PROVISIONED') && !inUpgradeMode) {
    showStep(3);
    renderStep3(s);
    if (s.status === 'PAID' && !s.provision) {
      runProvisionAgain();
    }
    return;
  }
  showStep(2);
  renderStep2(s);
}

function renderStep2(s) {
  const r = s.report;
  const gb = document.getElementById('gradeBadge');
  gb.textContent = r.gradeTitle || r.grade;
  gb.className = 'pill ' + (r.grade === 'GRADE_A' ? 'ok' : r.grade === 'GRADE_B' ? 'warn' : 'bad');
  document.getElementById('detectedPkgTag').textContent = r.detectedPackage || '';

  const zones = r.zoneTabs || [];
  const cats = r.menuCategoryTabs || [];
  const pays = r.paymentButtons || [];
  const grid = r.menuGrid;
  const gridTxt = grid && grid.cols >= 2 && grid.rows >= 2 ? `(${grid.cols}×${grid.rows} 격자)` : '';

  const headline = document.getElementById('explainHeadline');
  const detail = document.getElementById('explainDetail');
  if (r.grade === 'GRADE_A') {
    headline.textContent = '사장님 포스기, 1~4단계 전부 깔끔하게 읽힙니다!';
    detail.textContent =
      `확인해 보니 테이블 ${r.tableCount || 0}곳(${Math.max(1, zones.length)}개 구역), ` +
      `메뉴 대분류 ${cats.length}개, 식당 메뉴 ${r.menuCount || 0}개${gridTxt}(가격 포함), ` +
      `결제 버튼 ${pays.length}개까지 모두 정확히 읽힙니다. 원하시는 단계를 아래에서 골라 바로 시작해 보세요!`;
  } else if (r.grade === 'GRADE_B') {
    headline.textContent = '서빙 매니저(1단계)와 주방 KDS(2단계) 연동이 가능합니다!';
    detail.textContent =
      `테이블 ${r.tableCount || 0}곳과 주문·기능 버튼 ${(r.actionButtons || []).length}개가 정상 인식되었습니다. ` +
      `우선 1~2단계로 시작하고 추후 필요 시 확장하시는 것을 추천합니다.`;
  } else {
    headline.textContent = '이 포스기는 화면 읽기가 막혀 있어 연동이 어렵습니다.';
    detail.textContent =
      '단일 그래픽 캔버스 등으로 제작된 포스기라 안전을 위해 결제를 잠갔습니다. 불필요한 결제를 진행하지 마세요.';
  }

  // 통계 칸
  document.getElementById('stTables').textContent = `${r.tableCount || 0}곳`;
  document.getElementById('stZones').textContent = zones.length
    ? `${zones.length}개 (${zones.map((z) => z.label).join(', ')})`
    : '1개 (단일)';
  document.getElementById('stCats').textContent = cats.length
    ? `${cats.length}개 (${cats.map((c) => c.label).join(', ')})`
    : '0개';
  document.getElementById('stMenus').textContent = `${r.menuCount || 0}개 ${gridTxt}`;
  document.getElementById('stActions').textContent = `${(r.actionButtons || []).length}개`;
  document.getElementById('stPay').textContent = pays.length
    ? `${pays.length}개 (${pays.map((p) => p.label).slice(0, 3).join(', ')})`
    : '0개';

  drawHitboxes(r);

  // 메뉴(가격) 칩
  const menuList = Object.keys(r.menusByCategory || {}).length
    ? Object.values(r.menusByCategory).flat()
    : r.menuHitboxes || [];
  const seen = new Set();
  const chips = [];
  menuList.forEach((m) => {
    if (m && m.label && !seen.has(m.label)) {
      seen.add(m.label);
      chips.push(m.price ? `${m.label} · ${m.price}` : m.label);
    }
  });
  document.getElementById('menuChips').innerHTML = chips.length
    ? chips.slice(0, 24).map((c) => `<span class="chip">${esc(c)}</span>`).join('')
    : '<span class="muted small">감지된 메뉴 없음</span>';

  // 기본 모듈 선택 초기화
  if (selectedSet.size === 0) {
    if (s.paidModules && s.paidModules.length) {
      s.paidModules.forEach((m) => selectedSet.add(m));
      catalog.modules.forEach((m) => {
        if (!s.paidModules.includes(m.id) && r.grade === 'GRADE_A') selectedSet.add(m.id);
      });
    } else if (r.grade === 'GRADE_A') {
      ['serving', 'kds', 'voice', 'tablet'].forEach((id) => selectedSet.add(id));
    } else if (r.grade === 'GRADE_B') {
      ['serving', 'kds'].forEach((id) => selectedSet.add(id));
    }
  }

  const upBanner = document.getElementById('upgradeBanner');
  if (s.paidModules && s.paidModules.length > 0) {
    upBanner.classList.remove('hidden');
    upBanner.textContent = `차액 업그레이드 모드: 이미 결제하신 금액(${fmt(s.paidAmountTotal)})을 100% 차감하고 추가 차액만 계산됩니다.`;
  } else {
    upBanner.classList.add('hidden');
  }

  document.getElementById('chkAddonLte').checked = Boolean(s.hasLte);
  document.getElementById('chkAddonLte').disabled = Boolean(s.hasLte) || r.grade === 'GRADE_C';
  if (s.storeName) document.getElementById('storeNameInput').value = s.storeName;

  renderModuleList(s);
  refreshQuote();
}

function renderModuleList(s) {
  const owned = new Set(s.paidModules || []);
  const blocked = s.report?.grade === 'GRADE_C';
  const listEl = document.getElementById('moduleList');
  listEl.innerHTML = catalog.modules
    .map((m) => {
      const isOwned = owned.has(m.id);
      const isChecked = isOwned || selectedSet.has(m.id);
      return `
        <label class="module-card ${isOwned ? 'owned' : isChecked ? 'selected' : ''}">
          <input type="checkbox" ${isChecked ? 'checked' : ''} ${isOwned || blocked ? 'disabled' : ''}
            onchange="toggleModule('${m.id}', this.checked)">
          <div class="module-info">
            <div class="m-name">${esc(m.name)}${isOwned ? '<span class="owned-tag">보유중</span>' : ''}</div>
            <div class="m-desc">${esc(m.desc)}</div>
          </div>
          <div class="m-price">${fmt(m.price)}</div>
        </label>
      `;
    })
    .join('');
}

function toggleModule(id, checked) {
  if (checked) selectedSet.add(id);
  else selectedSet.delete(id);
  renderModuleList(currentSession);
  refreshQuote();
}

async function refreshQuote() {
  if (!currentSession) return;
  const addonLte = document.getElementById('chkAddonLte').checked;
  const res = await fetch(`/api/sessions/${encodeURIComponent(currentSession.code)}/quote`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ modules: Array.from(selectedSet), addonLte }),
  }).then((r) => r.json());
  if (!res.ok) return;

  const q = res.quote;
  currentQuote = q;
  document.getElementById('qListPrice').textContent = fmt(q.listPrice);
  document.getElementById('qDiscountPct').textContent = `${q.discountPercent}%`;
  document.getElementById('qDiscountAmt').textContent = `-${fmt(q.discountAmount)}`;

  const creditRow = document.getElementById('qCreditRow');
  creditRow.classList.toggle('hidden', q.alreadyPaidAmount <= 0);
  document.getElementById('qCreditAmt').textContent = `-${fmt(q.alreadyPaidAmount)}`;

  const lteRow = document.getElementById('qLteRow');
  lteRow.classList.toggle('hidden', !q.lteAddedNow);
  document.getElementById('qLteAmt').textContent = fmt(q.monthlyAddonPrice);

  document.getElementById('qTotalDue').textContent = fmt(q.totalDueNow);
  document.getElementById('qAiCreditHint').textContent =
    q.aiInitialCreditKrw > 0
      ? `결제 시 AI 자동 설정·자가수리 크레딧 ${fmt(q.aiInitialCreditKrw)}이 함께 충전됩니다.`
      : '추가로 선택된 항목이 없습니다.';

  const warnBox = document.getElementById('gradeWarningBox');
  if (q.warnings && q.warnings.length) {
    warnBox.classList.remove('hidden');
    warnBox.innerHTML = q.warnings.map((w) => `⚠️ ${esc(w)}`).join('<br>');
  } else {
    warnBox.classList.add('hidden');
  }

  const btn = document.getElementById('btnCheckout');
  if (q.blocked) {
    btn.disabled = true;
    btn.textContent = '🚫 연동 불가 포스기 (결제 차단됨)';
  } else if (q.totalDueNow <= 0) {
    btn.disabled = true;
    btn.textContent = '추가 결제할 기능을 선택해 주세요';
  } else {
    btn.disabled = false;
    if (q.monthlyAddonPrice > 0 && q.upgradeDelta > 0) {
      btn.textContent = `💳 지금 ${fmt(q.upgradeDelta)} 결제하고 매월 ${fmt(q.monthlyAddonPrice)} 결제하기`;
    } else if (q.monthlyAddonPrice > 0 && q.upgradeDelta <= 0) {
      btn.textContent = `💳 매월 ${fmt(q.monthlyAddonPrice)} 외부 LTE 원격 접속 시작하기`;
    } else {
      btn.textContent = q.isUpgrade
        ? `💳 차액 ${fmt(q.totalDueNow)} 업그레이드 결제하기`
        : `💳 ${fmt(q.totalDueNow)} 결제하고 AI 자동 설정 시작하기`;
    }
  }
}

async function submitCheckout() {
  if (!currentSession || !currentQuote || currentQuote.blocked) return;
  const btn = document.getElementById('btnCheckout');
  const msg = document.getElementById('checkoutMsg');
  btn.disabled = true;
  msg.textContent = '결제 승인 및 라이선스 발급 중...';

  const res = await fetch(`/api/sessions/${encodeURIComponent(currentSession.code)}/checkout`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      modules: Array.from(selectedSet),
      addonLte: document.getElementById('chkAddonLte').checked,
      storeName: document.getElementById('storeNameInput').value.trim(),
    }),
  }).then((r) => r.json());

  if (!res.ok) {
    msg.textContent = `❌ ${res.error || '결제 실패'}`;
    btn.disabled = false;
    return;
  }

  inUpgradeMode = false;
  currentSession = res.session;
  msg.textContent = '';
  showStep(3);
  renderStep3(currentSession);
  await runProvisionAgain();
}

async function runProvisionAgain() {
  if (!currentSession) return;
  document.getElementById('provisionSummaryText').textContent =
    '🤖 AI가 사장님 포스기 메뉴·테이블에 딱 맞는 전용 앱을 구성하는 중...';
  const res = await fetch(`/api/sessions/${encodeURIComponent(currentSession.code)}/provision`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({}),
  }).then((r) => r.json());
  if (!res.ok) {
    document.getElementById('provisionSummaryText').textContent = `오류: ${res.error || '생성 실패'}`;
    return;
  }
  currentSession = res.session;
  renderStep3(currentSession);
}

async function submitRevision() {
  if (!currentSession) return;
  const input = document.getElementById('reviseInput');
  const btn = document.getElementById('btnRevise');
  const msg = document.getElementById('reviseMsg');
  const text = input.value.trim() || '포스 화면 최신 상태 재반영';
  btn.disabled = true;
  msg.textContent = '✨ AI 엔진이 요청하신 수정 사항을 반영해 배포 파일을 갱신 중...';

  const res = await fetch(`/api/sessions/${encodeURIComponent(currentSession.code)}/revise`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ requestText: text }),
  }).then((r) => r.json());

  btn.disabled = false;
  if (!res.ok) {
    msg.textContent = `❌ ${res.error || '수정 실패'}`;
    return;
  }
  input.value = '';
  currentSession = res.session;
  renderStep3(currentSession);
  const p = currentSession.provision || {};
  msg.textContent = `✅ ${p.brandEngine || 'Hydrogen'} 엔진 적용 완료 (${p.tokenBucket || '1k+'} · ${Number(p.retailChargeKrw || 0).toLocaleString()} 크레딧 차감)`;
}

function renderStep3(s) {
  const isMasked = Boolean(s.licenseProtected && !s.licenseKey);
  document.getElementById('licenseKeyText').textContent = isMasked
    ? '🔒 보안 보호됨 (결제한 기기에서만 확인 가능)'
    : (s.licenseKey || '-');
  const badges = (s.paidModules || []).map((id) => {
    const m = catalog.modules.find((x) => x.id === id);
    return `<span class="pill ok">✅ ${esc(m ? m.name : id)}</span>`;
  });
  if (s.hasLte) badges.push('<span class="pill ok">📡 외부 LTE 원격 ON</span>');
  document.getElementById('activeModuleBadges').innerHTML = badges.join('');

  const ledger = s.tokenLedger || {};
  const prov = s.provision;
  const r = s.report || {};
  document.getElementById('ldModel').textContent = prov ? (prov.brandEngine || 'Google Gemini') : '생성 대기';
  document.getElementById('ldEscalated').textContent = prov ? (prov.tierLabel || '자동') : '-';
  document.getElementById('ldTokens').textContent = prov ? (prov.workloadGrade || '상') : '-';

  const chargeNow = prov ? Number(prov.retailChargeKrw || 0) : 0;
  const remainVal = Number(ledger.remainingKrw || 0);
  const beforeVal = remainVal + chargeNow;
  document.getElementById('ldCost').textContent = prov
    ? (prov.includedInPurchase
      ? '무료 포함 (-0 크레딧)'
      : `-${chargeNow.toLocaleString()} 크레딧`)
    : '-';
  document.getElementById('ldCredit').textContent = `${Number(ledger.creditKrw || 0).toLocaleString()} 크레딧`;
  document.getElementById('ldRemain').innerHTML =
    `<span class="muted small" style="display:block;font-weight:600;">${beforeVal.toLocaleString()} (-${chargeNow.toLocaleString()} 크레딧)</span>` +
    `<span style="display:block;">${remainVal.toLocaleString()} 크레딧</span>`;

  const noticeEl = document.getElementById('creditIncludedNotice');
  if (noticeEl) {
    noticeEl.innerHTML = !prov || prov.includedInPurchase
      ? `🎁 <b>고성능(${prov ? (prov.workloadGrade || '상') : '상'}) 맞춤 세팅</b>을 실행했지만 기존 결제에 기본 포함! <b>이번 생성은 차감 없이 보유하신 ${remainVal.toLocaleString()} 크레딧이 그대로</b> 유지됩니다.`
      : `✨ AI 맞춤 업데이트 적용 완료 (${beforeVal.toLocaleString()} → <b>${remainVal.toLocaleString()} 크레딧</b>)`;
  }

  if (prov && prov.configReady) {
    document.getElementById('provisionSummaryText').textContent =
      'AI 모델이 사장님 포스기에 딱 맞는 전용 설정을 완성했어요!';
  }

  // 오른쪽 검은 터미널 카드: 스크롤/복사 없이 매장 실제 테이블·메뉴+가격 라인만 세련되게 노출 (핵심 규칙은 SEALED)
  const zones = r.zoneTabs || [];
  const cats = r.menuCategoryTabs || [];
  const pays = r.paymentButtons || [];
  const grid = r.menuGrid;
  const gridTxt = grid && grid.cols >= 2 && grid.rows >= 2 ? `${grid.cols}x${grid.rows}` : 'CUSTOM';

  const menuList = Object.keys(r.menusByCategory || {}).length
    ? Object.values(r.menusByCategory).flat()
    : r.menuHitboxes || [];
  const seen = new Set();
  const uniqueMenus = [];
  menuList.forEach((m) => {
    if (m && m.label && !seen.has(m.label)) {
      seen.add(m.label);
      uniqueMenus.push({ name: m.label, price: m.price || '연동됨' });
    }
  });

  const shownMenus = uniqueMenus.slice(0, 8);
  const moreCount = Math.max(0, uniqueMenus.length - shownMenus.length);
  const menuLines = shownMenus.length
    ? shownMenus.map(
        (m, idx) =>
          `<span class="t-menu-line">    <span class="t-menu">"${esc(m.name)}"</span>: <span class="t-price">"${esc(m.price)}"</span>${idx < shownMenus.length - 1 || moreCount > 0 ? ',' : ''}</span>`
      )
    : ['<span class="t-menu-line">    <span class="t-ok">"auto_menu_sync": "ACTIVE"</span></span>'];
  if (moreCount > 0) {
    menuLines.push(`    <span class="t-dim">// ... 외 ${moreCount}개 매장 메뉴 실측 좌표 매핑 완료</span>\n`);
  }

  const headerLines = [
    `<span class="t-dim">// [${esc(s.storeName || s.code)}] 전용 앱 맞춤 프로파일 생성 완료</span>`,
    `<span class="t-ok">✔ STATUS</span>       : <span class="t-ok">${prov && prov.configReady ? 'VERIFIED & READY' : 'BUILDING...'}</span>`,
    `<span class="t-muted-line"><span class="t-key">store_license</span>  : "${esc(s.licenseKey || '-')}"</span>`,
    `<span class="t-muted-line"><span class="t-key">floor_zones</span>    : ${r.tableCount || 0} tables (${zones.length ? esc(zones.map((z) => z.label).join(', ')) : 'Single Hall'})</span>`,
    `<span class="t-muted-line"><span class="t-key">menu_layout</span>    : ${esc(gridTxt)} grid · [${cats.length ? esc(cats.map((c) => c.label).join(', ')) : '기본'}]</span>`,
    `<span class="t-muted-line"><span class="t-key">pay_triggers</span>   : [${pays.length ? esc(pays.map((p) => p.label).slice(0, 3).join(', ')) : 'AUTO'}]</span>`,
    `<span class="t-key">synced_menus</span>   : {`,
  ].join('\n');

  const footerLines = [
    `  <span class="t-muted-line">}</span>`,
    `<span class="t-muted-line"><span class="t-lock">core_rules</span>     : <span class="t-lock">[ENCRYPTED · LICENSE SEALED]</span></span>`,
  ].join('\n');

  document.getElementById('customTerminal').innerHTML = `${headerLines}\n${menuLines.join('')}${footerLines}`;
  document.getElementById('securityDeliveryNote').textContent =
    `🔒 포스 연동 핵심 코드는 보안 처리되어 라이선스(${s.licenseKey || '-'})가 인증된 사장님 전용 앱에만 자동 적용됩니다.`;
}

function openUpgradeMode() {
  inUpgradeMode = true;
  selectedSet = new Set(currentSession.paidModules || []);
  showStep(2);
  renderStep2(currentSession);
}

function drawHitboxes(r) {
  const cv = document.getElementById('webHitboxCanvas');
  const ctx = cv.getContext('2d');
  const sw = r.screenW || 1280;
  const sh = r.screenH || 800;
  ctx.clearRect(0, 0, cv.width, cv.height);
  const sx = cv.width / sw;
  const sy = cv.height / sh;

  const drawGroup = (list, color) => {
    ctx.strokeStyle = color;
    ctx.fillStyle = color;
    ctx.lineWidth = 2;
    ctx.font = '11px sans-serif';
    (list || []).forEach((b) => {
      const x = b.left * sx;
      const y = b.top * sy;
      const w = Math.max(4, (b.right - b.left) * sx);
      const h = Math.max(4, (b.bottom - b.top) * sy);
      ctx.globalAlpha = 0.2;
      ctx.fillRect(x, y, w, h);
      ctx.globalAlpha = 1;
      ctx.strokeRect(x, y, w, h);
      if (b.label) ctx.fillText(String(b.label).slice(0, 8), x + 3, Math.min(y + 13, cv.height - 3));
    });
  };

  drawGroup(r.tableHitboxes, '#10b981');
  drawGroup(r.zoneTabs, '#a855f7');
  drawGroup(r.menuCategoryTabs, '#ef4444');
  if (r.menuGrid && r.menuGrid.right > r.menuGrid.left) {
    const g = r.menuGrid;
    ctx.save();
    ctx.strokeStyle = '#60a5fa';
    ctx.lineWidth = 1.5;
    ctx.setLineDash([5, 4]);
    ctx.strokeRect(g.left * sx, g.top * sy, (g.right - g.left) * sx, (g.bottom - g.top) * sy);
    ctx.restore();
  }
  drawGroup(r.menuHitboxes, '#3b82f6');
  drawGroup(r.actionButtons, '#f59e0b');
}

async function uploadSampleScan(grade) {
  if (!currentSession) await startNewSession();
  const isC = grade === 'GRADE_C';
  const sampleReport = isC
    ? {
        grade: 'GRADE_C',
        gradeTitle: '🔴 Grade C · 지원 불가 (결제 비추천)',
        summary: '이 포스기에서는 화면 구조를 읽을 수 없어 연동이 어렵습니다.',
        detectedPackage: 'com.opaque.canvas.pos',
        screenW: 1280,
        screenH: 800,
        tableCount: 0,
        tableHitboxes: [],
        zoneTabs: [],
        menuCount: 0,
        menuCategoryTabs: [],
        menuHitboxes: [],
        actionButtons: [],
        paymentButtons: [],
      }
    : {
        grade: 'GRADE_A',
        gradeTitle: '🟢 Grade A · 완전 가능 (전체 기능 추천)',
        summary: '테이블 17곳, 메뉴 대분류 2개와 식당 메뉴 25개(5×5 격자), 결제 버튼 2개가 모두 정상 인식되었습니다.',
        detectedPackage: 'com.sample.restaurant.pos',
        screenW: 1280,
        screenH: 800,
        tableCount: 17,
        tableHitboxes: Array.from({ length: 10 }, (_, i) => ({
          label: String(i + 1),
          left: 180 + (i % 5) * 190,
          top: 190 + Math.floor(i / 5) * 170,
          right: 350 + (i % 5) * 190,
          bottom: 340 + Math.floor(i / 5) * 170,
        })),
        zoneTabs: [{ label: '1층', left: 180, top: 100, right: 290, bottom: 150 }],
        menuCategoryTabs: [
          { label: '메뉴', left: 530, top: 105, right: 650, bottom: 165 },
          { label: '기타', left: 660, top: 105, right: 780, bottom: 165 },
        ],
        menuCount: 25,
        menuGrid: { left: 530, top: 210, right: 1245, bottom: 656, cols: 5, rows: 5 },
        menuHitboxes: [
          { label: '대표정식', price: '11,000원', left: 530, top: 210, right: 668, bottom: 294 },
          { label: '제육볶음', price: '12,000원', left: 674, top: 210, right: 812, bottom: 294 },
          { label: '김치찌개', price: '10,000원', left: 818, top: 210, right: 956, bottom: 294 },
          { label: '세트할인', price: '-3,000원', left: 1106, top: 210, right: 1245, bottom: 294 },
          { label: '모주', price: '0원', left: 1106, top: 390, right: 1245, bottom: 474 },
          { label: '공기밥', price: '1,000원', left: 530, top: 480, right: 668, bottom: 564 },
        ],
        actionButtons: [
          { label: '현금', left: 20, top: 720, right: 160, bottom: 785 },
          { label: '카드(간편결제)', left: 170, top: 720, right: 340, bottom: 785 },
          { label: '주문', left: 1080, top: 720, right: 1250, bottom: 785 },
        ],
        paymentButtons: [
          { label: '현금', left: 20, top: 720, right: 160, bottom: 785 },
          { label: '카드(간편결제)', left: 170, top: 720, right: 340, bottom: 785 },
        ],
      };

  selectedSet.clear();
  await fetch('/api/sessions/upload', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code: currentSession.code, report: sampleReport, stages: {} }),
  });
}

function esc(s) {
  return String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

init();
