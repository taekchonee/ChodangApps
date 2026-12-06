import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { MODULES, ADDON_LTE, calculateQuote } from './src/pricing.mjs';
import { SessionStore } from './src/store.mjs';
import {
  generatePosConfigWithRouting,
  toBrandEngine,
  formatCoarseTokens,
  formatWorkloadGrade,
  computeRetailCreditCharge,
} from './src/geminiRouter.mjs';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const PUBLIC_DIR = path.join(__dirname, 'public');
const DEFAULT_DATA_FILE = path.join(__dirname, 'data', 'store.json');
const DEFAULT_APK_PATH = path.resolve(
  __dirname,
  '..',
  'android',
  'scout',
  'build',
  'outputs',
  'apk',
  'debug',
  'scout-debug.apk'
);
const DEFAULT_UNIFIED_APK_PATH = path.resolve(
  __dirname,
  '..',
  'android',
  'unified',
  'build',
  'outputs',
  'apk',
  'debug',
  'unified-debug.apk'
);

function parsePriceInt(raw) {
  const num = Number.parseInt(String(raw || '').replace(/[^0-9-]/g, ''), 10);
  return Number.isFinite(num) ? num : 0;
}

function buildMenuCatalogFromReport(storeName, report) {
  const r = report || {};
  const byCat = r.menusByCategory && Object.keys(r.menusByCategory).length
    ? r.menusByCategory
    : { '기본 메뉴': r.menuHitboxes || [] };
  const categories = Object.entries(byCat).map(([catName, items], cIdx) => {
    const seen = new Set();
    const mapped = [];
    for (const m of Array.isArray(items) ? items : []) {
      const name = String(m?.label || '').trim();
      if (!name || seen.has(name)) continue;
      seen.add(name);
      mapped.push({
        id: `m_${cIdx}_${mapped.length}`,
        name,
        posName: name,
        price: parsePriceInt(m.price),
        desc: '',
        extra: false,
        low: false,
        batch: false,
        aliases: [],
      });
    }
    return { name: catName, items: mapped };
  }).filter((c) => c.items.length > 0);

  return {
    storeTitle: storeName || '스마트 매장 메뉴판',
    delayNoticeMin: 20,
    categories,
    quickRequests: ['물 더 주세요', '앞접시 주세요', '벨 눌러주세요'],
  };
}

function serveApkFile(res, method, filePath, downloadName, notFoundMsg) {
  if (!fs.existsSync(filePath)) {
    return sendJson(res, 404, { error: notFoundMsg });
  }
  const stat = fs.statSync(filePath);
  res.writeHead(200, {
    'Content-Type': 'application/vnd.android.package-archive',
    'Content-Length': stat.size,
    'Content-Disposition': `attachment; filename="${downloadName}"`,
    'Cache-Control': 'no-store',
  });
  if (method === 'HEAD') return res.end();
  fs.createReadStream(filePath).pipe(res);
}

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
};

function parseCookies(req) {
  const raw = String(req?.headers?.cookie || '');
  const out = {};
  for (const part of raw.split(';')) {
    const idx = part.indexOf('=');
    if (idx <= 0) continue;
    const k = part.slice(0, idx).trim();
    const v = part.slice(idx + 1).trim();
    if (k) out[k] = decodeURIComponent(v);
  }
  return out;
}

function sessionCookieName(code) {
  return `saas_sid_${String(code || '').replace(/[^A-Za-z0-9]/g, '')}`;
}

function makeSessionCookieHeader(session) {
  const name = sessionCookieName(session.code);
  return `${name}=${encodeURIComponent(session.accessToken)}; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000`;
}

function hasSessionAccess(req, session) {
  if (!session || !session.accessToken) return false;
  const headerTok = String(req?.headers?.['x-session-token'] || '').trim();
  if (headerTok && headerTok === session.accessToken) return true;
  const cookies = parseCookies(req);
  const cookieTok = cookies[sessionCookieName(session.code)];
  return Boolean(cookieTok && cookieTok === session.accessToken);
}

function sendJson(res, status, obj, extraHeaders = {}) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
    'Access-Control-Allow-Headers': 'Content-Type, x-session-token, x-license-key',
    'Cache-Control': 'no-store',
    ...extraHeaders,
  });
  res.end(body);
}

async function readJsonBody(req, maxBytes = 6 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > maxBytes) {
        reject(new Error('요청 본문이 너무 큽니다.'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      const raw = Buffer.concat(chunks).toString('utf8').trim();
      if (!raw) return resolve({});
      try {
        resolve(JSON.parse(raw));
      } catch {
        reject(new Error('올바른 JSON 형식이 아닙니다.'));
      }
    });
    req.on('error', reject);
  });
}

export function createAppServer({
  dataFile = DEFAULT_DATA_FILE,
  apkPath = DEFAULT_APK_PATH,
  geminiApiKey = process.env.GEMINI_API_KEY || '',
  fetchImpl = globalThis.fetch,
} = {}) {
  const store = new SessionStore(dataFile);
  const sseClients = new Map(); // code -> Set<ServerResponse>

  function broadcast(code, eventName, data) {
    const set = sseClients.get(code);
    if (!set || set.size === 0) return;
    const payload = `event: ${eventName}\ndata: ${JSON.stringify(data)}\n\n`;
    for (const client of set) {
      try {
        client.write(payload);
      } catch {
        set.delete(client);
      }
    }
  }

  function sanitizeSessionForClient(session, { revealSecret = false } = {}) {
    if (!session) return null;
    const report = session.scan?.report || null;
    const rawLedger = session.tokenLedger || {};
    const rawLogs = Array.isArray(rawLedger.usageLogs) ? rawLedger.usageLogs : [];

    // 과거 저장된 세션(CD-JXDS 등)과 신규 세션 모두 고객 응답에서 내부 모델명/도매 원가/정확한 토큰수를 100% 차단
    const publicLogs = rawLogs.map((log) => {
      const isInitial = log.task === 'initial_setup' || log.task === 'pos_config_generation';
      const internalModel = log.internal?.model || log.model || '';
      const esc = Boolean(log.internal?.escalated ?? log.escalated);
      const brand = toBrandEngine(internalModel, esc);
      const tokSum = Number(log.internal?.promptTokens ?? log.promptTokens ?? 0) +
        Number(log.internal?.outputTokens ?? log.outputTokens ?? 0);
      return {
        at: log.at,
        task: isInitial ? 'initial_setup' : 'ai_revision',
        taskLabel: isInitial ? '초기 맞춤 자동 세팅' : 'AI 맞춤 수정·배포',
        requestNote: log.requestNote || '',
        brandEngine: brand.brandName,
        tierLabel: brand.tierLabel,
        tokenBucket: log.tokenBucket || formatCoarseTokens(tokSum),
        workloadGrade: formatWorkloadGrade({
          task: isInitial ? 'initial_setup' : 'ai_revision',
          totalTokens: tokSum,
          escalated: esc,
        }),
        retailChargeKrw: isInitial ? 0 : Number(log.retailChargeKrw || 0),
        includedInPurchase: Boolean(log.includedInPurchase ?? isInitial),
      };
    });

    const spentCustomer = publicLogs.reduce((sum, l) => sum + (l.retailChargeKrw || 0), 0);
    const creditKrw = Number(rawLedger.creditKrw || 0);
    const remainingKrw = Math.max(0, Number((creditKrw - spentCustomer).toFixed(0)));

    let publicProvision = null;
    if (session.provision) {
      const p = session.provision;
      const isInitial = p.task === 'initial_setup' || !p.task;
      const brand = toBrandEngine(p.modelUsed || '', Boolean(p.escalated));
      const tokSum = Number(p.promptTokens || 0) + Number(p.outputTokens || 0);
      publicProvision = {
        provisionedAt: p.provisionedAt,
        task: isInitial ? 'initial_setup' : 'ai_revision',
        brandEngine: brand.brandName,
        tierLabel: brand.tierLabel,
        tokenBucket: p.tokenBucket || formatCoarseTokens(tokSum),
        workloadGrade: formatWorkloadGrade({
          task: isInitial ? 'initial_setup' : 'ai_revision',
          totalTokens: tokSum,
          escalated: Boolean(p.escalated),
        }),
        retailChargeKrw: isInitial ? 0 : Number(p.retailChargeKrw || 0),
        includedInPurchase: Boolean(p.includedInPurchase ?? isInitial),
        configReady: Boolean(p.posConfig?.configured),
        securedDelivery: true,
      };
    }

    const hasPaidLicense = Boolean(session.licenseKey);
    const exposedLicenseKey = !hasPaidLicense || revealSecret ? session.licenseKey : null;
    const licenseProtected = Boolean(hasPaidLicense && !revealSecret);

    return {
      code: session.code,
      storeName: session.storeName,
      status: session.status,
      createdAt: session.createdAt,
      updatedAt: session.updatedAt,
      uploadedAt: session.scan?.uploadedAt || null,
      report,
      stageKeys: Object.keys(session.scan?.stages || {}),
      paidModules: session.paidModules,
      paidAmountTotal: session.paidAmountTotal,
      hasLte: session.hasLte,
      entitlement: session.entitlement,
      licenseKey: exposedLicenseKey,
      licenseProtected,
      payments: session.payments,
      tokenLedger: {
        creditKrw,
        spentKrw: spentCustomer,
        remainingKrw,
        usageLogs: publicLogs,
        topupLogs: Array.isArray(rawLedger.topupLogs) ? rawLedger.topupLogs : [],
      },
      provision: publicProvision,
    };
  }

  const server = http.createServer(async (req, res) => {
    try {
      const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
      const pathname = url.pathname;

      if (req.method === 'OPTIONS') {
        res.writeHead(204, {
          'Access-Control-Allow-Origin': '*',
          'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
          'Access-Control-Allow-Headers': 'Content-Type, x-session-token, x-license-key',
        });
        res.end();
        return;
      }

      // 헬스체크 & 가격표
      if (req.method === 'GET' && pathname === '/api/health') {
        return sendJson(res, 200, {
          ok: true,
          geminiConfigured: Boolean(geminiApiKey),
          apkAvailable: fs.existsSync(apkPath),
          modules: MODULES,
          addonLte: ADDON_LTE,
        });
      }

      // 최신 선발대 / 전용 본앱 APK 다운로드
      if ((req.method === 'GET' || req.method === 'HEAD') && pathname === '/downloads/scout-debug.apk') {
        return serveApkFile(res, req.method, apkPath, 'pos-scout.apk', '선발대 APK 파일이 아직 빌드되지 않았습니다.');
      }
      if ((req.method === 'GET' || req.method === 'HEAD') && pathname === '/downloads/unified-debug.apk') {
        return serveApkFile(res, req.method, DEFAULT_UNIFIED_APK_PATH, 'pos-plus-app.apk', '전용 본앱 APK 파일이 아직 빌드되지 않았습니다.');
      }

      // 운영자(사장님) 전용 내부 원가·실제 모델 장부 조회
      if (req.method === 'GET' && pathname === '/api/admin/ledger') {
        const items = store.listRecent(30).map((s) => ({
          code: s.code,
          storeName: s.storeName,
          status: s.status,
          paidAmountTotal: s.paidAmountTotal,
          wholesaleCostKrw: s.tokenLedger?.internalWholesaleCostKrw || 0,
          customerCreditRemainingKrw: s.tokenLedger?.remainingKrw || 0,
          usageLogs: s.tokenLedger?.usageLogs || [],
        }));
        return sendJson(res, 200, { ok: true, items });
      }

      // 유료 본앱(com.chodang.unified) 원터치 라이선스 활성화: posConfig + 모듈 권한 + 메뉴판 일괄 내려주기
      if (req.method === 'POST' && pathname === '/api/licenses/activate') {
        const body = await readJsonBody(req);
        const rawKey = String(body.licenseKey || req.headers['x-license-key'] || '').trim().toUpperCase();
        const rawCode = String(body.code || '').trim().toUpperCase();
        const session = (rawCode ? store.getSession(rawCode) : null) || store.findByLicenseKey(rawKey);
        if (!session || !session.licenseKey || session.licenseKey.toUpperCase() !== rawKey) {
          return sendJson(res, 403, { ok: false, error: '유효하지 않은 라이선스 키입니다.' });
        }
        if (session.paidModules.length === 0 || !session.provision?.posConfig) {
          return sendJson(res, 402, { ok: false, error: '아직 결제 및 AI 맞춤 세팅이 완료되지 않았습니다.' });
        }
        const report = session.scan?.report || {};
        const menuCatalog = buildMenuCatalogFromReport(session.storeName || session.code, report);
        return sendJson(res, 200, {
          ok: true,
          code: session.code,
          storeName: session.storeName || `매장 (${session.code})`,
          licenseKey: session.licenseKey,
          entitlement: session.entitlement,
          posConfig: session.provision.posConfig,
          menuCatalog,
          tableCount: report.tableCount || 0,
          menuCount: report.menuCount || menuCatalog.categories.reduce((s, c) => s + c.items.length, 0),
        });
      }

      // 1) 새 진단 세션 발급 (HttpOnly 비밀 토큰 쿠키 함께 발급)
      if (req.method === 'POST' && pathname === '/api/sessions') {
        const body = await readJsonBody(req);
        const session = store.createSession({ storeName: body.storeName });
        return sendJson(
          res,
          201,
          { ok: true, session: sanitizeSessionForClient(session, { revealSecret: true }) },
          { 'Set-Cookie': makeSessionCookieHeader(session) }
        );
      }

      // 최근 세션 목록 (라이선스 키 마스킹)
      if (req.method === 'GET' && pathname === '/api/sessions') {
        return sendJson(res, 200, {
          ok: true,
          sessions: store.listRecent(10).map((s) => sanitizeSessionForClient(s, { revealSecret: hasSessionAccess(req, s) })),
        });
      }

      // 2) 포스 선발대 원터치 업로드
      if (req.method === 'POST' && pathname === '/api/sessions/upload') {
        const body = await readJsonBody(req);
        const code = body.code || body.pairingCode || url.searchParams.get('code') || '';
        const payload = body.session || body;
        if (!payload?.report) {
          return sendJson(res, 400, { ok: false, error: '스캔 리포트(report)가 비어 있습니다.' });
        }
        const { session, autoMatched } = store.attachScan(code, payload);
        const view = sanitizeSessionForClient(session);
        broadcast(session.code, 'session_updated', view);
        return sendJson(res, 200, {
          ok: true,
          code: session.code,
          autoMatched,
          message: `진단 결과가 웹사이트(${session.code})로 전송되었습니다!`,
          session: view,
        });
      }

      // 세션별 라우트 매칭
      const match = pathname.match(/^\/api\/sessions\/([^/]+)(?:\/(events|quote|checkout|provision|revise|topup|pos-config))?$/);
      if (match) {
        const code = decodeURIComponent(match[1]).trim().toUpperCase();
        const action = match[2] || '';
        const session = store.getSession(code);
        if (!session) {
          return sendJson(res, 404, { ok: false, error: `세션(${code})을 찾을 수 없습니다.` });
        }
        const canSeeSecret = hasSessionAccess(req, session);

        // SSE 실시간 푸시
        if (req.method === 'GET' && action === 'events') {
          res.writeHead(200, {
            'Content-Type': 'text/event-stream; charset=utf-8',
            'Cache-Control': 'no-cache, no-transform',
            Connection: 'keep-alive',
            'Access-Control-Allow-Origin': '*',
          });
          if (!sseClients.has(code)) sseClients.set(code, new Set());
          sseClients.get(code).add(res);
          res.write(`event: session_updated\ndata: ${JSON.stringify(sanitizeSessionForClient(session, { revealSecret: canSeeSecret }))}\n\n`);
          const ping = setInterval(() => {
            try {
              res.write(': ping\n\n');
            } catch {
              clearInterval(ping);
            }
          }, 20000);
          req.on('close', () => {
            clearInterval(ping);
            sseClients.get(code)?.delete(res);
          });
          return;
        }

        // 세션 단건 조회 (결제 전이면 본인 브라우저에 HttpOnly 토큰 바인딩, 결제 후엔 토큰 일치 시만 라이선스 노출)
        if (req.method === 'GET' && !action) {
          const isUnpaid = !session.licenseKey;
          const extra = isUnpaid && !canSeeSecret ? { 'Set-Cookie': makeSessionCookieHeader(session) } : {};
          return sendJson(
            res,
            200,
            { ok: true, session: sanitizeSessionForClient(session, { revealSecret: canSeeSecret || isUnpaid }) },
            extra
          );
        }

        // 실시간 견적 계산
        if (req.method === 'POST' && action === 'quote') {
          const body = await readJsonBody(req);
          const quote = calculateQuote({
            selectedModules: body.modules || [],
            addonLte: Boolean(body.addonLte),
            alreadyPaidModules: session.paidModules,
            alreadyPaidAmount: session.paidAmountTotal,
            alreadyHasLte: session.hasLte,
            grade: session.scan?.report?.grade || 'NOT_SCANNED',
          });
          return sendJson(res, 200, { ok: true, quote });
        }

        // 결제 승인 (묶음 할인 + 차액 업그레이드, Grade C 차단)
        if (req.method === 'POST' && action === 'checkout') {
          const body = await readJsonBody(req);
          const grade = session.scan?.report?.grade || 'NOT_SCANNED';
          if (grade === 'NOT_SCANNED') {
            return sendJson(res, 400, { ok: false, error: '포스기 스캔 완료 후 결제할 수 있습니다.' });
          }
          const quote = calculateQuote({
            selectedModules: body.modules || [],
            addonLte: Boolean(body.addonLte),
            alreadyPaidModules: session.paidModules,
            alreadyPaidAmount: session.paidAmountTotal,
            alreadyHasLte: session.hasLte,
            grade,
          });
          if (quote.blocked) {
            return sendJson(res, 403, { ok: false, error: 'Grade C 포스기는 연동 불가로 결제가 차단됩니다.', quote });
          }
          if (quote.selectedModules.length === 0) {
            return sendJson(res, 400, { ok: false, error: '최소 1개 이상의 기능을 선택해 주세요.' });
          }
          if (quote.totalDueNow <= 0) {
            return sendJson(res, 400, { ok: false, error: '추가 결제할 항목이 없습니다.', quote });
          }

          const { session: updated, payment } = store.recordCheckout(code, quote, {
            storeName: body.storeName,
          });
          const view = sanitizeSessionForClient(updated, { revealSecret: true });
          broadcast(code, 'session_updated', sanitizeSessionForClient(updated, { revealSecret: false }));
          return sendJson(
            res,
            200,
            { ok: true, payment, quote, session: view },
            { 'Set-Cookie': makeSessionCookieHeader(updated) }
          );
        }

        // 선불 AI 크레딧 추가 충전 (2,000 / 3,000 / 5,000원, 무기한 이월, 선택 기부 옵션)
        if (req.method === 'POST' && action === 'topup') {
          if (session.paidModules.length === 0) {
            return sendJson(res, 402, { ok: false, error: '모듈 결제 완료 후 크레딧을 충전할 수 있습니다.' });
          }
          const body = await readJsonBody(req);
          const { session: updated, topup } = store.recordTopup(code, {
            amountKrw: body.amountKrw,
            donate: Boolean(body.donate),
          });
          const view = sanitizeSessionForClient(updated, { revealSecret: canSeeSecret });
          broadcast(code, 'session_updated', sanitizeSessionForClient(updated, { revealSecret: false }));
          return sendJson(res, 200, { ok: true, topup, session: view });
        }

        // 결제 완료 후 최초 AI 자동 세팅 (초기 결제 금액 내 기본 포함, 고객 크레딧 차감 0)
        if (req.method === 'POST' && action === 'provision') {
          if (session.paidModules.length === 0 || session.payments.length === 0) {
            return sendJson(res, 402, {
              ok: false,
              error: '결제 완료 전에는 AI 자동 설정을 실행할 수 없습니다.',
            });
          }
          if (!session.scan) {
            return sendJson(res, 400, { ok: false, error: '스캔 데이터가 없습니다.' });
          }
          const result = await generatePosConfigWithRouting({
            scan: session.scan,
            apiKey: geminiApiKey,
            fetchImpl,
          });
          result.retailChargeKrw = computeRetailCreditCharge({
            task: 'initial_setup',
            wholesaleCostKrw: result.tokenCostKrw,
            escalated: result.escalated,
          });
          const updated = store.recordProvision(code, result, { task: 'initial_setup' });
          const view = sanitizeSessionForClient(updated, { revealSecret: canSeeSecret });
          broadcast(code, 'session_updated', sanitizeSessionForClient(updated, { revealSecret: false }));
          return sendJson(res, 200, { ok: true, provision: view.provision, session: view });
        }

        // 추후 AI 맞춤 수정·재분석·배포 요청 (원가 비공개 · 소비자가 기준 크레딧 차감)
        if (req.method === 'POST' && action === 'revise') {
          if (session.paidModules.length === 0 || session.payments.length === 0) {
            return sendJson(res, 402, { ok: false, error: '결제 완료 후 수정 요청이 가능합니다.' });
          }
          const body = await readJsonBody(req);
          const requestNote = String(body.requestText || body.note || '포스기 변경사항 반영').trim();
          const result = await generatePosConfigWithRouting({
            scan: session.scan,
            revisionNote: requestNote,
            currentConfig: session.provision?.posConfig || null,
            apiKey: geminiApiKey,
            fetchImpl,
          });
          result.retailChargeKrw = computeRetailCreditCharge({
            task: 'ai_revision',
            wholesaleCostKrw: result.tokenCostKrw,
            escalated: result.escalated,
          });
          const updated = store.recordProvision(code, result, {
            task: 'ai_revision',
            requestNote,
          });
          const view = sanitizeSessionForClient(updated, { revealSecret: canSeeSecret });
          broadcast(code, 'session_updated', sanitizeSessionForClient(updated, { revealSecret: false }));
          return sendJson(res, 200, { ok: true, provision: view.provision, session: view });
        }

        // 인증된 전용 앱(라이선스 키 일치)에만 내부 포스 연동 규칙을 내려줌 (일반 웹 접근 차단)
        if (req.method === 'GET' && action === 'pos-config') {
          const providedKey = String(
            req.headers['x-license-key'] || url.searchParams.get('licenseKey') || ''
          ).trim();
          if (!session.licenseKey || providedKey !== session.licenseKey) {
            return sendJson(res, 403, {
              ok: false,
              error: '보안 보호됨: 유효한 매장 라이선스 키로 인증된 전용 앱에서만 받을 수 있습니다.',
            });
          }
          if (!session.provision?.posConfig) {
            return sendJson(res, 404, { ok: false, error: '아직 생성된 포스 설정이 없습니다.' });
          }
          res.writeHead(200, {
            'Content-Type': 'application/json; charset=utf-8',
            'Cache-Control': 'no-store',
          });
          res.end(JSON.stringify(session.provision.posConfig, null, 2));
          return;
        }
      }

      // 짧은 설치 랜딩 (/go) 및 정적 파일 서빙 (public/)
      if (req.method === 'GET' || req.method === 'HEAD') {
        const rel = pathname === '/' ? 'index.html' : (pathname === '/go' ? 'go.html' : pathname.replace(/^\/+/, ''));
        const safePath = path.normalize(rel).replace(/^(\.\.[/\\])+/, '');
        const target = path.join(PUBLIC_DIR, safePath);
        if (target.startsWith(PUBLIC_DIR) && fs.existsSync(target) && fs.statSync(target).isFile()) {
          const ext = path.extname(target).toLowerCase();
          const stat = fs.statSync(target);
          res.writeHead(200, {
            'Content-Type': MIME_TYPES[ext] || 'application/octet-stream',
            'Content-Length': stat.size,
            'Cache-Control': 'no-store',
          });
          if (req.method === 'HEAD') return res.end();
          fs.createReadStream(target).pipe(res);
          return;
        }
      }

      sendJson(res, 404, { ok: false, error: '페이지를 찾을 수 없습니다.' });
    } catch (err) {
      sendJson(res, Number(err?.statusCode) || 500, { ok: false, error: err?.message || '서버 내부 오류' });
    }
  });

  return { server, store };
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(__filename);
if (isMain) {
  const port = Number(process.env.PORT || 3000);
  const { server } = createAppServer();
  server.listen(port, '0.0.0.0', () => {
    console.log(`SAAS_WEB_LISTENING http://0.0.0.0:${port}`);
  });
}
