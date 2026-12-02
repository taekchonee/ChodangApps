// 웹앱(구글시트)에서 오늘 발주 추천을 받아 번호 목록으로 출력 (계산은 apps-script/Code.gs 의 recommendCore_)
// 사용: node analyze.mjs [--json]
import { writeFileSync, mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { loadConfig, callWebApp, STATE_DIR } from './common.mjs';

const cfg = loadConfig();
const r = await callWebApp(cfg, 'recommend');
const list = r.list.map(x => ({ no: x.no, name: x.name, line: x.line, lastDate: x.lastDate, daysSince: x.daysSince, cycle: x.cycle, status: x.status, category: x.category }));

mkdirSync(STATE_DIR, { recursive: true });
writeFileSync(join(STATE_DIR, 'recommendations.json'), JSON.stringify({ date: r.date, list }, null, 2));

if (process.argv.includes('--json')) { console.log(JSON.stringify(r, null, 2)); process.exit(0); }

console.log(`[${r.date}] 발주 추천 (마지막 발주 ${r.lastOrder})${r.lookahead ? ' — 내일 쉬는 날이라 하루 앞당겨 추천' : ''}`);
for (const x of r.list) console.log(`${String(x.no).padStart(2)}. ${x.line}  — ${x.status} (마지막 ${x.lastDate}, ${x.daysSince}일 경과 / 평균주기 ${x.cycle}일${x.confidence === 'low' ? ', 이력 적음' : ''})`);
if (!r.list.length) console.log('오늘은 추천할 품목이 없습니다.');
if (r.upcoming.length) console.log(`\n곧 필요: ${r.upcoming.map(x => `${x.name}(${x.nextDate})`).join(', ')}`);
if (r.seasonal.length) console.log(`작년 이맘때 주문: ${r.seasonal.map(x => `${x.name}(${x.lastYear})`).join(', ')}`);
if (r.snoozed.length) console.log(`재고 있음(보류): ${r.snoozed.map(x => `${x.name}(${x.until}까지)`).join(', ')}`);
if (r.stale.length) console.log(`한동안 안 시킨 품목(계절/중단?): ${r.stale.map(x => `${x.name}(${x.daysSince}일)`).join(', ')}`);
if (r.unknown.length) console.log(`\n[참고] 품목사전에 없는 표기: ${r.unknown.join(' / ')} — 구글시트 '품목사전' 탭에 추가하면 분석에 포함됩니다.`);
