import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { calculateQuote } from '../src/pricing.mjs';
import { generatePosConfigWithRouting, validatePosConfig } from '../src/geminiRouter.mjs';
import { createAppServer } from '../server.mjs';

const SAMPLE_SCAN_A = {
  stages: {
    order: {
      stage: 'order',
      windowClass: 'com.sample.pos.OrderActivity',
      nodes: [
        { viewId: 'com.sample.pos:id/btnExit', cls: 'Button', text: '닫기' },
        { viewId: 'com.sample.pos:id/orderList', cls: 'ListView', text: '' },
      ],
    },
  },
  report: {
    grade: 'GRADE_A',
    gradeTitle: '🟢 Grade A · 완전 가능',
    detectedPackage: 'com.sample.pos',
    screenW: 1280,
    screenH: 800,
    tableCount: 17,
    zoneTabs: [{ label: '1층', left: 180, top: 100, right: 290, bottom: 150 }],
    menuCategoryTabs: [
      { label: '메뉴', left: 530, top: 105, right: 650, bottom: 165 },
      { label: '기타', left: 660, top: 105, right: 780, bottom: 165 },
    ],
    menuCount: 25,
    menuGrid: { left: 530, top: 210, right: 1245, bottom: 656, cols: 5, rows: 5 },
    menuHitboxes: [
      { label: '대표정식', price: '11,000원', left: 530, top: 210, right: 668, bottom: 294 },
      { label: '모주', price: '0원', left: 1106, top: 390, right: 1245, bottom: 474 },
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
  },
};

test('묶음 할인(10%/15%/25%) 및 차액 업그레이드 계산 검증', () => {
  const q1 = calculateQuote({ selectedModules: ['serving'], grade: 'GRADE_A' });
  assert.equal(q1.bundlePrice, 99000);
  assert.equal(q1.discountPercent, 0);

  const q2 = calculateQuote({ selectedModules: ['serving', 'kds'], grade: 'GRADE_A' });
  assert.equal(q2.discountPercent, 10);
  assert.equal(q2.bundlePrice, 178200);

  const q4 = calculateQuote({
    selectedModules: ['serving', 'kds', 'voice', 'tablet'],
    grade: 'GRADE_A',
  });
  assert.equal(q4.discountPercent, 25);
  assert.equal(q4.bundlePrice, 342000);

  // 1단계(99,000원) 결제 후 풀패키지(342,000원) 차액 업그레이드 -> 정확히 243,000원만 청구
  const qUpgrade = calculateQuote({
    selectedModules: ['serving', 'kds', 'voice', 'tablet'],
    alreadyPaidModules: ['serving'],
    alreadyPaidAmount: 99000,
    grade: 'GRADE_A',
  });
  assert.equal(qUpgrade.isUpgrade, true);
  assert.equal(qUpgrade.upgradeDelta, 243000);
  assert.equal(qUpgrade.totalDueNow, 243000);

  // Grade C 결제 차단
  const qC = calculateQuote({ selectedModules: ['serving'], grade: 'GRADE_C' });
  assert.equal(qC.blocked, true);
});

test('Gemini 단계별 라우팅: 1단계 Flash 실패 시 2단계 Pro 자동 승격 및 토큰 원가 누적', async () => {
  let callCount = 0;
  const mockFetch = async (url) => {
    callCount++;
    if (callCount === 1) {
      assert.match(url, /gemini-3\.6-flash/);
      return {
        ok: true,
        json: async () => ({
          candidates: [{ content: { parts: [{ text: '{"configured": false}' }] } }],
          usageMetadata: { promptTokenCount: 1000, candidatesTokenCount: 200 },
        }),
      };
    }
    assert.match(url, /gemini-3\.1-pro-preview/);
    const validCfg = {
      configured: true,
      id: 'auto_sample_pos',
      displayName: '샘플 포스 규칙',
      version: 1,
      explicitPackage: 'com.sample.pos',
      packagePatterns: ['com.sample.pos'],
      windows: { saleClassSuffix: 'OrderActivity', dialogClassContains: 'Dialog' },
      regexRules: {
        tableLabel: '^\\d+$',
        amount: '[0-9,]+원',
        itemQty: '^(.+)\\s(\\d+)$',
        saleTableHeader: '테이블/(\\d+)',
        priceSuffix: '\\s*-?[0-9,]+원$',
      },
      selectors: { closeBtnIdSuffix: 'btnExit', orderListIdSuffix: 'orderList', discountBtnText: '할인', serviceBtnText: '서비스' },
      dialogRules: { cancelDialogKeyword: '취소', cancelRegex: '취소', payRegex: '결제' },
      orderFlow: { submitBtnText: '주문', cardBtnPrimary: '카드', cardBtnSecondary: '간편결제', optionPopupTitle: '옵션', cardPromptText: '카드', payBlockedText: '불가', confirmBtnText: '확인' },
      receiptSkip: { enabled: false, delaySec: 5, triggerTexts: ['영수증'], skipBtnText: '미출력' },
    };
    return {
      ok: true,
      json: async () => ({
        candidates: [{ content: { parts: [{ text: JSON.stringify(validCfg) }] } }],
        usageMetadata: { promptTokenCount: 1200, candidatesTokenCount: 400 },
      }),
    };
  };

  const result = await generatePosConfigWithRouting({
    scan: SAMPLE_SCAN_A,
    apiKey: 'test-dummy-key',
    fetchImpl: mockFetch,
  });

  assert.equal(callCount, 2);
  assert.equal(result.mode, 'gemini');
  assert.equal(result.modelUsed, 'gemini-3.1-pro-preview');
  assert.equal(result.brandEngine, 'Google Gemini');
  assert.equal(result.escalated, true);
  assert.equal(result.attempts.length, 2);
  assert.equal(result.promptTokens, 2200);
  assert.equal(result.outputTokens, 600);
  assert.ok(result.tokenCostKrw > 0);
  assert.equal(validatePosConfig(result.posConfig).ok, true);
});

test('E2E 서버 흐름: 세션 발급 → 원터치 자동매칭 업로드 → 결제 전 AI 차단 → 결제 → 프로비저닝 → 차액 업그레이드 → Grade C 차단', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'saas-web-test-'));
  const dataFile = path.join(tmpDir, 'store.json');

  const mockFetch = async () => ({
    ok: true,
    json: async () => ({
      candidates: [
        {
          content: {
            parts: [
              {
                text: JSON.stringify({
                  configured: true,
                  id: 'auto_com_sample_pos',
                  displayName: 'com.sample.pos 자동 규칙',
                  version: 1,
                  explicitPackage: 'com.sample.pos',
                  packagePatterns: ['com.sample.pos'],
                  windows: { saleClassSuffix: 'OrderActivity', dialogClassContains: 'Dialog' },
                  regexRules: {
                    tableLabel: '^\\d+$',
                    amount: '[0-9,]+원',
                    itemQty: '^(.+)\\s(\\d+)$',
                    saleTableHeader: '테이블/(\\d+)',
                    priceSuffix: '\\s*-?[0-9,]+원$',
                  },
                  selectors: { closeBtnIdSuffix: 'btnExit', orderListIdSuffix: 'orderList', discountBtnText: '할인', serviceBtnText: '서비스' },
                  dialogRules: { cancelDialogKeyword: '취소', cancelRegex: '취소', payRegex: '결제' },
                  orderFlow: { submitBtnText: '주문', cardBtnPrimary: '카드', cardBtnSecondary: '간편결제', optionPopupTitle: '옵션', cardPromptText: '카드', payBlockedText: '불가', confirmBtnText: '확인' },
                  receiptSkip: { enabled: false, delaySec: 5, triggerTexts: ['영수증'], skipBtnText: '미출력' },
                }),
              },
            ],
          },
        },
      ],
      usageMetadata: { promptTokenCount: 900, candidatesTokenCount: 350 },
    }),
  });

  const { server } = createAppServer({ dataFile, geminiApiKey: 'test-key', fetchImpl: mockFetch });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const base = `http://127.0.0.1:${port}`;

  try {
    // 1) 세션 생성
    const created = await fetch(`${base}/api/sessions`, { method: 'POST', body: '{}' }).then((r) => r.json());
    assert.equal(created.ok, true);
    const code = created.session.code;

    // 2) 코드 비우고 업로드해도 최신 대기 세션에 원터치 자동 매칭
    const uploaded = await fetch(`${base}/api/sessions/upload`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code: '', session: SAMPLE_SCAN_A }),
    }).then((r) => r.json());
    assert.equal(uploaded.ok, true);
    assert.equal(uploaded.code, code);
    assert.equal(uploaded.session.status, 'SCANNED');

    // 3) 결제 전 AI 호출 시도 -> 402 차단 확인 (API 비용 0원 보장)
    const unpaidProv = await fetch(`${base}/api/sessions/${code}/provision`, { method: 'POST', body: '{}' });
    assert.equal(unpaidProv.status, 402);

    // 4) 1단계(서빙 매니저 99,000원) 결제 + HttpOnly 토큰 쿠키 발급 확인
    const paid1Resp = await fetch(`${base}/api/sessions/${code}/checkout`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ modules: ['serving'], storeName: '테스트 식당' }),
    });
    const sessionCookie = (paid1Resp.headers.get('set-cookie') || '').split(';')[0];
    assert.ok(sessionCookie.startsWith('saas_sid_'));
    const paid1 = await paid1Resp.json();
    assert.equal(paid1.ok, true);
    assert.equal(paid1.payment.amountPaid, 99000);
    assert.ok(paid1.session.licenseKey.startsWith('LIC-'));
    assert.ok(paid1.session.tokenLedger.creditKrw > 0);

    // 4-1) 주소창 코드만 알고 쿠키/토큰 없는 타인 조회 시 licenseKey 마스킹, 본인 쿠키로 재조회 시 정상 노출 확인
    const anonView = await fetch(`${base}/api/sessions/${code}`).then((r) => r.json());
    assert.equal(anonView.session.licenseKey, null);
    assert.equal(anonView.session.licenseProtected, true);
    const ownerView = await fetch(`${base}/api/sessions/${code}`, {
      headers: { cookie: sessionCookie },
    }).then((r) => r.json());
    assert.equal(ownerView.session.licenseKey, paid1.session.licenseKey);
    assert.equal(ownerView.session.licenseProtected, false);

    // 5) 결제 후 최초 AI 자동 세팅 -> Google Gemini · 자동 · 처리량 상 · 크레딧 차감 0원 & posConfig 비노출 검증
    const prov = await fetch(`${base}/api/sessions/${code}/provision`, { method: 'POST', body: '{}' }).then((r) => r.json());
    assert.equal(prov.ok, true);
    assert.equal(prov.provision.brandEngine, 'Google Gemini');
    assert.equal(prov.provision.tierLabel, '자동');
    assert.equal(prov.provision.workloadGrade, '상');
    assert.equal(prov.provision.includedInPurchase, true);
    assert.equal(prov.provision.retailChargeKrw, 0);
    assert.equal(prov.provision.configReady, true);
    assert.equal(prov.provision.posConfig, undefined);
    assert.equal(prov.session.tokenLedger.spentKrw, 0);
    assert.equal(prov.session.tokenLedger.remainingKrw, prov.session.tokenLedger.creditKrw);
    const provStr = JSON.stringify(prov);
    assert.equal(provStr.includes('gemini-'), false);
    assert.equal(provStr.includes('regexRules'), false);
    assert.equal(provStr.includes('saleClassSuffix'), false);

    // 5-0) /pos-config 다운로드 엔드포인트는 라이선스 키 없으면 403 차단, 전용 키 인증 시에만 200 반환
    const unauthCfg = await fetch(`${base}/api/sessions/${code}/pos-config`);
    assert.equal(unauthCfg.status, 403);
    const authCfg = await fetch(`${base}/api/sessions/${code}/pos-config`, {
      headers: { 'x-license-key': paid1.session.licenseKey },
    });
    assert.equal(authCfg.status, 200);
    const authCfgJson = await authCfg.json();
    assert.equal(authCfgJson.configured, true);

    // 5-0-b) 유료 본앱 원터치 활성화 API(/api/licenses/activate) 인증 및 메뉴판 자동 조립 검증
    const badAct = await fetch(`${base}/api/licenses/activate`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ licenseKey: 'LIC-INVALID', code }),
    });
    assert.equal(badAct.status, 403);
    const okAct = await fetch(`${base}/api/licenses/activate`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ licenseKey: paid1.session.licenseKey, code }),
    }).then((r) => r.json());
    assert.equal(okAct.ok, true);
    assert.equal(okAct.posConfig.configured, true);
    assert.equal(okAct.entitlement.serving, true);
    assert.equal(okAct.menuCatalog.categories[0].items[0].price, 11000);

    // 5-1) 관리자 내부 장부(/api/admin/ledger)에만 실제 도매 원가·실제 모델명이 기록되는지 확인
    const admin = await fetch(`${base}/api/admin/ledger`).then((r) => r.json());
    assert.equal(admin.ok, true);
    const adminRow = admin.items.find((x) => x.code === code);
    assert.ok(adminRow.wholesaleCostKrw > 0);
    assert.equal(adminRow.usageLogs[0].internal.model, 'gemini-3.6-flash');

    // 5-2) 추후 AI 맞춤 수정·배포 요청(/revise) 시 소비자가 기준 크레딧 차감 확인
    const rev = await fetch(`${base}/api/sessions/${code}/revise`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ requestText: '할인 버튼 문구 반영' }),
    }).then((r) => r.json());
    assert.equal(rev.ok, true);
    assert.equal(rev.provision.brandEngine, 'Google Gemini');
    assert.equal(rev.provision.tierLabel, '자동');
    assert.equal(rev.provision.workloadGrade, '상');
    assert.equal(rev.provision.includedInPurchase, false);
    assert.ok(rev.provision.retailChargeKrw >= 500);
    assert.equal(rev.session.tokenLedger.spentKrw, rev.provision.retailChargeKrw);
    assert.equal(rev.session.tokenLedger.remainingKrw, rev.session.tokenLedger.creditKrw - rev.provision.retailChargeKrw);
    assert.equal(JSON.stringify(rev).includes('gemini-'), false);

    // 6) 남은 3개 모듈 차액 업그레이드 -> 정확히 243,000원만 결제
    const paid2 = await fetch(`${base}/api/sessions/${code}/checkout`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ modules: ['serving', 'kds', 'voice', 'tablet'] }),
    }).then((r) => r.json());
    assert.equal(paid2.ok, true);
    assert.equal(paid2.payment.isUpgrade, true);
    assert.equal(paid2.payment.amountPaid, 243000);
    assert.equal(paid2.session.paidModules.length, 4);

    // 6-1) 추가 선불 크레딧 충전 (2,000/5,000원, 무기한 이월, 기부 옵션, 잘못된 금액 400 차단) 및 /go 랜딩 확인
    const badTopup = await fetch(`${base}/api/sessions/${code}/topup`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ amountKrw: 1000 }),
    });
    assert.equal(badTopup.status, 400);
    const okTopup = await fetch(`${base}/api/sessions/${code}/topup`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', cookie: sessionCookie },
      body: JSON.stringify({ amountKrw: 5000, donate: true }),
    }).then((r) => r.json());
    assert.equal(okTopup.ok, true);
    assert.equal(okTopup.topup.amountKrw, 5000);
    assert.equal(okTopup.topup.donate, true);
    assert.equal(okTopup.topup.expiresAt, null);
    assert.equal(okTopup.session.tokenLedger.creditKrw, paid2.session.tokenLedger.creditKrw + 5000);

    const goRes = await fetch(`${base}/go`);
    assert.equal(goRes.status, 200);
    const goHtml = await goRes.text();
    assert.ok(goHtml.includes('Play Protect'));

    // 7) Grade C 세션 결제 차단(403) 검증
    const cCreated = await fetch(`${base}/api/sessions`, { method: 'POST', body: '{}' }).then((r) => r.json());
    await fetch(`${base}/api/sessions/upload`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        code: cCreated.session.code,
        report: { grade: 'GRADE_C', detectedPackage: 'com.opaque.pos' },
        stages: {},
      }),
    });
    const cPay = await fetch(`${base}/api/sessions/${cCreated.session.code}/checkout`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ modules: ['serving'] }),
    });
    assert.equal(cPay.status, 403);
  } finally {
    server.close();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
