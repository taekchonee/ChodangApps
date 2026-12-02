// 선택한 번호로 발주 문자를 만들고(미리보기) --send 시 휴대폰 앱 발송 대기열에 등록
// 사용:
//   node order.mjs 1 3 6                 → 문자 미리보기
//   node order.mjs 1 "3=백오이 15kg 2박스" "+쑥갓 4kg 1박스" --send
//     N        : 추천 목록 N번을 기본 문구로
//     N=문구   : N번 품목을 다른 수량/문구로
//     +문구    : 추천 목록에 없는 품목 추가
//   node order.mjs --status               → 대기열 상태 확인
import { readFileSync, existsSync } from 'node:fs';
import { join } from 'node:path';
import { loadConfig, callWebApp, buildMatcher, STATE_DIR } from './common.mjs';

const cfg = loadConfig();
const args = process.argv.slice(2);

if (args.includes('--status')) {
  const { queue } = await callWebApp(cfg, 'queue');
  if (!queue.length) console.log('대기열이 비어 있습니다.');
  for (const q of queue) console.log(`${q.id} | ${q.status} | 등록 ${q.createdAt}${q.sentAt ? ' | 발송 ' + q.sentAt : ''}\n  ${q.items.map(i => i.line).join(', ')}`);
  process.exit(0);
}

const recPath = join(STATE_DIR, 'recommendations.json');
if (!existsSync(recPath)) { console.error('먼저 node analyze.mjs 를 실행하세요.'); process.exit(1); }
const rec = JSON.parse(readFileSync(recPath, 'utf8'));
const match = buildMatcher(cfg.items);

const items = [];
for (const a of args.filter(a => !a.startsWith('--'))) {
  for (const tok of /^[\d,\s]+$/.test(a) ? a.split(/[,\s]+/).filter(Boolean) : [a]) {
    let m;
    if ((m = tok.match(/^(\d+)$/))) {
      const r = rec.list.find(x => x.no === +m[1]);
      if (!r) throw new Error(`${m[1]}번은 추천 목록에 없습니다.`);
      items.push({ name: r.name, line: r.line });
    } else if ((m = tok.match(/^(\d+)\s*=\s*(.+)$/))) {
      const r = rec.list.find(x => x.no === +m[1]);
      if (!r) throw new Error(`${m[1]}번은 추천 목록에 없습니다.`);
      items.push({ name: r.name, line: m[2].trim() });
    } else if (tok.startsWith('+')) {
      const line = tok.slice(1).trim();
      items.push({ name: match(line) || line, line });
    } else throw new Error(`이해할 수 없는 항목: ${tok}`);
  }
}
if (!items.length) { console.error('발주할 번호를 입력하세요. 예) node order.mjs 1 3 6'); process.exit(1); }

// 신선식품 먼저, 한 줄 띄우고 공산품 (분류는 추천 목록 → 없으면 config.json 품목)
const catOf = name => rec.list.find(x => x.name === name)?.category || cfg.items.find(x => x.name === name)?.category || '신선';
const fresh = items.filter(i => catOf(i.name) !== '공산품').map(i => `*${i.line.replace(/^\*+\s*/, '')}`);
const goods = items.filter(i => catOf(i.name) === '공산품').map(i => `*${i.line.replace(/^\*+\s*/, '')}`);
const body = fresh.length && goods.length ? [...fresh, '', ...goods] : [...fresh, ...goods];
const message = [cfg.storeName, '-', ...body, '-', '부탁드립니다'].join('\n');
console.log('----- 발주 문자 미리보기 -----');
console.log(message);
console.log('------------------------------');
console.log(`받는 번호: ${cfg.recipient || '(미설정)'}`);

if (args.includes('--send')) {
  if (!cfg.recipient) throw new Error('config.json 의 recipient(받는 번호)를 먼저 입력하세요.');
  const { id } = await callWebApp(cfg, 'enqueue', { recipient: cfg.recipient, message, items });
  console.log(`\n대기열 등록 완료 (ID ${id}). 휴대폰의 '발주문자' 앱에서 [발송]을 누르면 문자가 나가고 시트에 자동 기록됩니다.`);
}
