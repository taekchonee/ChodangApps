// Code.gs 의 추천 계산(recommendCore_)을 PC에서 실제 시트 이력으로 시험
// 사용: node test-core.mjs [2026-11-25]
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import vm from 'node:vm';
import { loadConfig, callWebApp, ROOT } from './common.mjs';

const ctx = vm.createContext({});
vm.runInContext(readFileSync(join(ROOT, 'apps-script', 'Code.gs'), 'utf8') + '\n;this.__ = { recommendCore_, parseDay_, P };', ctx);
const { recommendCore_, parseDay_, P } = ctx.__;

const cfg = loadConfig();
const { values } = await callWebApp(cfg, 'history');
const today = parseDay_(process.argv[2] || new Date().toISOString().slice(0, 10));
const r = recommendCore_(values, cfg.items, {}, today, P);
delete r.cycles;
console.log(JSON.stringify(r, null, 1));
