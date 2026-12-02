// config.json 의 품목 별칭을 구글시트 '품목사전' 탭으로 옮김 (처음 한 번)
// 사용: node seed-items.mjs [--force]   (--force: 시트 내용을 config.json 으로 덮어씀)
import { loadConfig, callWebApp } from './common.mjs';

const cfg = loadConfig();
const r = await callWebApp(cfg, 'seedItems', { items: cfg.items, force: process.argv.includes('--force') });
console.log(r.skipped ? `품목사전에 이미 ${r.count}개가 있어 그대로 둡니다 (--force 로 덮어쓰기).` : `품목사전에 ${r.count}개를 넣었습니다.`);
