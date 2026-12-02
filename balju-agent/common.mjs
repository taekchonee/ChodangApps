// 발주에이전트 공통 함수: 설정 로드, 웹앱 호출, 시트 이력 파싱
import { readFileSync, existsSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

export const ROOT = dirname(fileURLToPath(import.meta.url));
export const STATE_DIR = join(ROOT, 'state');

export function loadConfig() {
  const cfg = JSON.parse(readFileSync(join(ROOT, 'config.json'), 'utf8'));
  const localPath = join(ROOT, 'config.local.json'); // 토큰 등 비공개 값(선택)
  if (existsSync(localPath)) {
    for (const [k, v] of Object.entries(JSON.parse(readFileSync(localPath, 'utf8')))) if (v !== '' && v != null) cfg[k] = v;
  }
  return cfg;
}

// Apps Script 웹앱 호출. GET 은 조회, POST 는 대기열 등록.
export async function callWebApp(cfg, action, body) {
  if (!cfg.webAppUrl || !cfg.token) {
    throw new Error('config.json(또는 config.local.json)에 webAppUrl 과 token 을 먼저 입력하세요.');
  }
  const url = `${cfg.webAppUrl}?action=${encodeURIComponent(action)}&token=${encodeURIComponent(cfg.token)}`;
  const res = body
    ? await fetch(url, { method: 'POST', headers: { 'Content-Type': 'text/plain;charset=utf-8' }, body: JSON.stringify(body), redirect: 'follow' })
    : await fetch(url, { redirect: 'follow' });
  const text = await res.text();
  let data;
  try { data = JSON.parse(text); } catch { throw new Error(`웹앱 응답이 JSON이 아닙니다 (HTTP ${res.status}): ${text.slice(0, 200)}`); }
  if (!data.ok) throw new Error(`웹앱 오류: ${data.error}`);
  return data;
}

// "2026. 11. 22." 또는 "2026-11-22" → 자정 기준 Date
export function parseDate(s) {
  if (/^\d{5}$/.test(String(s).trim())) { // 시트 날짜 일련번호(예: 46351)
    const d = new Date(Date.UTC(1899, 11, 30) + Number(s) * 86400000);
    return new Date(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate());
  }
  const m = String(s).match(/(\d{4})\D+(\d{1,2})\D+(\d{1,2})/);
  return m ? new Date(+m[1], +m[2] - 1, +m[3]) : null;
}

export function fmtSheetDate(d) { return `${d.getFullYear()}. ${d.getMonth() + 1}. ${d.getDate()}.`; }
export function fmtShort(d) { return `${d.getMonth() + 1}/${d.getDate()}`; }
export const DAY = 86400000;
export function daysBetween(a, b) { return Math.round((b - a) / DAY); }

// 괄호 밖의 쉼표로만 나눔
export function splitItems(text) {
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

// 표기 하나를 config.items 의 품목으로 매칭 (가장 긴 별칭 우선)
export function buildMatcher(items) {
  const pairs = items.flatMap(it => (it.aliases && it.aliases.length ? it.aliases : [it.name]).map(a => [a, it.name])).sort((x, y) => y[0].length - x[0].length);
  return entry => { for (const [alias, name] of pairs) if (entry.includes(alias)) return name; return null; };
}

// 시트 values(헤더 포함) → [{date, entries:[원문]}]
export function parseHistory(values) {
  const rows = [];
  for (const r of values) {
    const d = parseDate(r[0]);
    if (!d || !r[1]) continue;
    rows.push({ date: d, entries: splitItems(r[1]) });
  }
  rows.sort((a, b) => a.date - b.date);
  return rows;
}

// 조건부/대체 메모 제거한 기본 주문 문구
export function cleanLine(s) {
  return s.replace(/\((조건부|대체[^)]*|없으면[^)]*)\)/g, '').replace(/\s{2,}/g, ' ').trim();
}
