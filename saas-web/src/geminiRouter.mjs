// Gemini 단계별 라우팅(1단계 Flash → 실패 시 2단계 Pro 자동 승격) + 실시간 토큰 원가(KRW) 계산

const USD_TO_KRW = 1400;

export const MODEL_PRICING_USD_PER_1M = {
  'gemini-3.6-flash': { input: 0.3, output: 1.2 },
  'gemini-3.1-pro-preview': { input: 2.0, output: 12.0 },
};

export const TIER1_MODEL = 'gemini-3.6-flash';
export const TIER2_MODEL = 'gemini-3.1-pro-preview';

/**
 * 고객 노출용 AI 엔진 브랜드명 매핑 (실제 내부 모델명은 숨기고 브랜드명만 노출, 추후 버전명만 교체 가능)
 */
export const BRAND_ENGINE_MAP = {
  'gemini-3.6-flash': { brandName: 'Google Gemini', tierLabel: '자동' },
  'gemini-3.1-pro-preview': { brandName: 'Google Gemini', tierLabel: '자동' },
  'local-heuristic': { brandName: 'Google Gemini', tierLabel: '자동' },
};

export function toBrandEngine(internalModel, escalated = false) {
  if (BRAND_ENGINE_MAP[internalModel]) return BRAND_ENGINE_MAP[internalModel];
  return { brandName: 'Google Gemini', tierLabel: '자동' };
}

/**
 * 작업량 등급(상/중/하) 계산: 전체 포스 매핑 또는 정밀 추론 작업은 '상'
 */
export function formatWorkloadGrade({ task = 'initial_setup', totalTokens = 0, escalated = false } = {}) {
  if (task === 'initial_setup' || escalated || Number(totalTokens || 0) >= 800) return '상';
  if (Number(totalTokens || 0) >= 350) return '중';
  return '하';
}

/**
 * 정확한 토큰 숫자를 숨기고 대략 구간('500+', '1k+', '2k+' 등)으로 마스킹한다.
 */
export function formatCoarseTokens(totalTokens) {
  const n = Math.max(0, Number(totalTokens || 0));
  if (n === 0) return '기본 제공';
  if (n < 500) return '300+';
  if (n < 1000) return '500+';
  if (n < 2000) return '1k+';
  if (n < 5000) return '2k+';
  if (n < 10000) return '5k+';
  return '10k+';
}

/**
 * 최초 생성 시에는 결제 금액 내 포함(고객 크레딧 차감 0).
 * 추후 수정·분석·코드수정·배포 요청 시에는 원가가 드러나지 않도록 소비자가 기준 서비스 크레딧을 차감한다.
 */
export function computeRetailCreditCharge({ task = 'initial_setup', wholesaleCostKrw = 0, escalated = false } = {}) {
  if (task === 'initial_setup') return 0;
  const baseServiceFee = escalated ? 1200 : 500;
  const markedUp = Math.ceil((wholesaleCostKrw * 8 + baseServiceFee) / 100) * 100;
  return Math.max(baseServiceFee, markedUp);
}

export function computeTokenCostKrw(model, promptTokens = 0, outputTokens = 0) {
  const rate = MODEL_PRICING_USD_PER_1M[model] || MODEL_PRICING_USD_PER_1M[TIER1_MODEL];
  const usd = (promptTokens / 1_000_000) * rate.input + (outputTokens / 1_000_000) * rate.output;
  return Number((usd * USD_TO_KRW).toFixed(4));
}

export function validatePosConfig(cfg) {
  if (!cfg || typeof cfg !== 'object') return { ok: false, reason: 'JSON 객체가 아님' };
  if (cfg.configured !== true) return { ok: false, reason: 'configured != true' };
  if (!cfg.explicitPackage || typeof cfg.explicitPackage !== 'string') {
    return { ok: false, reason: 'explicitPackage 누락' };
  }
  if (!cfg.regexRules || !cfg.regexRules.tableLabel || !cfg.regexRules.priceSuffix) {
    return { ok: false, reason: 'regexRules 필수 필드 누락' };
  }
  if (!cfg.orderFlow || !cfg.orderFlow.submitBtnText) {
    return { ok: false, reason: 'orderFlow.submitBtnText 누락' };
  }
  if (!cfg.windows || !cfg.selectors || !cfg.dialogRules || !cfg.receiptSkip) {
    return { ok: false, reason: '하위 규칙 블록 누락' };
  }
  return { ok: true };
}

/**
 * 스캔된 report/stages만 바탕으로 포스 규칙(PosConfig) 초안을 생성하는 순수 휴리스틱 폴백.
 * 특정 POS 브랜드 하드코딩 없이, 스캔된 패키지·윈도우·버튼 라벨만 그대로 반영한다.
 */
export function buildHeuristicPosConfig(scan) {
  const report = scan?.report || {};
  const stages = scan?.stages || {};
  const pkg = String(report.detectedPackage || '').trim() || 'unknown.pos.app';

  const orderStage = stages.order || Object.entries(stages).find(([k]) => k.startsWith('order:'))?.[1];
  const saleClass = String(orderStage?.windowClass || '');
  const saleClassSuffix = saleClass ? saleClass.split('.').pop() : 'OrderActivity';

  const actionButtons = Array.isArray(report.actionButtons) ? report.actionButtons : [];
  const paymentButtons = Array.isArray(report.paymentButtons) ? report.paymentButtons : [];
  const findLabel = (list, keywords, fallback) => {
    const hit = list.find((b) => keywords.some((kw) => String(b.label || '').includes(kw)));
    return hit ? String(hit.label) : fallback;
  };

  const submitBtnText = findLabel(actionButtons, ['주문', '등록', '확인'], '주문');
  const cardBtn = findLabel([...paymentButtons, ...actionButtons], ['카드', '간편결제'], '카드');
  const discountBtnText = findLabel(actionButtons, ['할인'], '할인');
  const serviceBtnText = findLabel(actionButtons, ['서비스'], '서비스');

  const closeNode = (orderStage?.nodes || []).find((n) => {
    const vid = String(n.viewId || '').toLowerCase();
    const txt = String(n.text || '').trim();
    return vid.includes('close') || txt === '닫기' || txt === 'X';
  });
  const closeBtnIdSuffix = closeNode?.viewId ? String(closeNode.viewId).split('/').pop() : '';

  const listNode = (orderStage?.nodes || []).find((n) =>
    String(n.cls || '').includes('ListView') || String(n.cls || '').includes('RecyclerView')
  );
  const orderListIdSuffix = listNode?.viewId ? String(listNode.viewId).split('/').pop() : '';

  return {
    configured: true,
    id: `auto_${pkg.replace(/[^a-zA-Z0-9]/g, '_').slice(0, 32)}`,
    displayName: `${pkg} 자동 매핑 규칙`,
    version: 1,
    explicitPackage: pkg,
    packagePatterns: [pkg],
    windows: {
      saleClassSuffix,
      dialogClassContains: 'Dialog',
    },
    regexRules: {
      tableLabel: '^([1-9]\\d{0,2}|[Tt]-?\\d{1,3}|포장\\s*\\d{0,3})$',
      amount: '-?[0-9][0-9,]*원',
      itemQty: '^(.+?)\\s+(\\d+)개?$',
      saleTableHeader: '(테이블|포장)\\s*/\\s*(\\d+)',
      priceSuffix: '\\s*-?[0-9][0-9,]*원$',
    },
    selectors: {
      closeBtnIdSuffix,
      orderListIdSuffix,
      discountBtnText,
      serviceBtnText,
    },
    dialogRules: {
      cancelDialogKeyword: '취소',
      cancelRegex: '(주문|결제).{0,6}취소',
      payRegex: '(결제|승인).{0,6}완료',
    },
    orderFlow: {
      submitBtnText,
      cardBtnPrimary: cardBtn.includes('카드') ? '카드' : cardBtn,
      cardBtnSecondary: cardBtn.includes('간편결제') ? '간편결제' : '',
      optionPopupTitle: '옵션',
      cardPromptText: '카드',
      payBlockedText: '진행할 수 없',
      confirmBtnText: '확인',
    },
    receiptSkip: {
      enabled: paymentButtons.some((b) => String(b.label || '').includes('영수증')),
      delaySec: 5,
      triggerTexts: ['영수증', '출력'],
      skipBtnText: '미출력',
    },
  };
}

function buildCompactScanDigest(scan) {
  const report = scan?.report || {};
  const stages = scan?.stages || {};
  const stageMeta = {};
  for (const [k, s] of Object.entries(stages)) {
    stageMeta[k] = {
      windowClass: s?.windowClass || '',
      nodeCount: Array.isArray(s?.nodes) ? s.nodes.length : 0,
      sampleViewIds: (s?.nodes || [])
        .map((n) => String(n.viewId || '').split('/').pop())
        .filter(Boolean)
        .filter((v, i, arr) => arr.indexOf(v) === i)
        .slice(0, 20),
    };
  }
  return {
    detectedPackage: report.detectedPackage || '',
    grade: report.grade || '',
    tableCount: report.tableCount || 0,
    zoneTabs: (report.zoneTabs || []).map((z) => z.label),
    menuCategoryTabs: (report.menuCategoryTabs || []).map((c) => c.label),
    menuCount: report.menuCount || 0,
    menuGrid: report.menuGrid || null,
    sampleMenus: (report.menuHitboxes || []).slice(0, 10).map((m) => ({
      label: m.label,
      price: m.price || '',
    })),
    actionButtons: (report.actionButtons || []).map((a) => ({ label: a.label, detail: a.detail })),
    paymentButtons: (report.paymentButtons || []).map((p) => ({ label: p.label, detail: p.detail })),
    stageMeta,
  };
}

function extractJsonObject(text) {
  const trimmed = String(text || '').trim();
  const fenced = trimmed.match(/```(?:json)?\s*([\s\S]*?)```/i);
  const candidate = fenced ? fenced[1].trim() : trimmed;
  const start = candidate.indexOf('{');
  const end = candidate.lastIndexOf('}');
  if (start === -1 || end <= start) {
    throw new Error('JSON 블록을 찾을 수 없음');
  }
  return JSON.parse(candidate.slice(start, end + 1));
}

async function callGeminiModel({ model, apiKey, prompt, fetchImpl }) {
  const url = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(
    model
  )}:generateContent?key=${encodeURIComponent(apiKey)}`;

  const res = await fetchImpl(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      contents: [{ role: 'user', parts: [{ text: prompt }] }],
      generationConfig: {
        temperature: 0.1,
        responseMimeType: 'application/json',
      },
    }),
  });

  if (!res.ok) {
    const errText = await res.text().catch(() => '');
    throw new Error(`Gemini HTTP ${res.status}: ${errText.slice(0, 160)}`);
  }

  const data = await res.json();
  const rawText = data?.candidates?.[0]?.content?.parts?.[0]?.text || '';
  const usage = data?.usageMetadata || {};
  const promptTokens = Number(usage.promptTokenCount || 0);
  const outputTokens = Number(usage.candidatesTokenCount || 0);
  const costKrw = computeTokenCostKrw(model, promptTokens, outputTokens);

  return { rawText, promptTokens, outputTokens, costKrw };
}

/**
 * Gemini 단계별 라우팅 실행:
 * 1) 1단계 저비용 고속 모델(gemini-2.5-flash) 호출 → JSON 및 PosConfig 필수 스키마 검증
 * 2) 실패 시 2단계 상위 추론 모델(gemini-2.5-pro)로 자동 승격 재시도
 * 3) API 키가 없거나 두 단계 모두 네트워크/할당량 실패 시 휴리스틱 폴백으로 투명 표기
 */
export async function generatePosConfigWithRouting({
  scan,
  revisionNote = '',
  currentConfig = null,
  apiKey = process.env.GEMINI_API_KEY || '',
  fetchImpl = globalThis.fetch,
} = {}) {
  const digest = buildCompactScanDigest(scan);
  const baseline = currentConfig && validatePosConfig(currentConfig).ok ? currentConfig : buildHeuristicPosConfig(scan);

  if (!apiKey || typeof fetchImpl !== 'function') {
    const brand = toBrandEngine('local-heuristic', false);
    return {
      mode: 'heuristic_fallback',
      modelUsed: 'local-heuristic',
      brandEngine: brand.brandName,
      tierLabel: brand.tierLabel,
      escalated: false,
      promptTokens: 0,
      outputTokens: 0,
      tokenBucket: formatCoarseTokens(0),
      tokenCostKrw: 0,
      attempts: [{ tier: 0, model: 'local-heuristic', ok: true, reason: 'API 키 미설정 폴백' }],
      posConfig: baseline,
    };
  }

  const promptParts = [
    'You are an Android POS Accessibility rule generator.',
    'Given the scanned POS UI digest below, output ONLY valid JSON matching the exact PosConfig schema shown in the template.',
    'Do not invent package names or button texts that conflict with the scan digest. Keep configured=true.',
    `Scan digest:\n${JSON.stringify(digest)}`,
    `Schema template:\n${JSON.stringify(baseline)}`,
  ];
  if (revisionNote && String(revisionNote).trim()) {
    promptParts.push(`Owner revision request (apply accurately to the JSON config):\n${String(revisionNote).trim()}`);
  }
  const prompt = promptParts.join('\n\n');

  const attempts = [];
  let totalPromptTokens = 0;
  let totalOutputTokens = 0;
  let totalCostKrw = 0;

  // Tier 1: Flash
  try {
    const r1 = await callGeminiModel({ model: TIER1_MODEL, apiKey, prompt, fetchImpl });
    totalPromptTokens += r1.promptTokens;
    totalOutputTokens += r1.outputTokens;
    totalCostKrw += r1.costKrw;
    const parsed1 = extractJsonObject(r1.rawText);
    const v1 = validatePosConfig(parsed1);
    if (v1.ok) {
      attempts.push({ tier: 1, model: TIER1_MODEL, ok: true, costKrw: r1.costKrw });
      const brand = toBrandEngine(TIER1_MODEL, false);
      return {
        mode: 'gemini',
        modelUsed: TIER1_MODEL,
        brandEngine: brand.brandName,
        tierLabel: brand.tierLabel,
        escalated: false,
        promptTokens: totalPromptTokens,
        outputTokens: totalOutputTokens,
        tokenBucket: formatCoarseTokens(totalPromptTokens + totalOutputTokens),
        tokenCostKrw: Number(totalCostKrw.toFixed(4)),
        attempts,
        posConfig: parsed1,
      };
    }
    attempts.push({ tier: 1, model: TIER1_MODEL, ok: false, reason: v1.reason, costKrw: r1.costKrw });
  } catch (err) {
    attempts.push({ tier: 1, model: TIER1_MODEL, ok: false, reason: err.message });
  }

  // Tier 2: Escalate to Pro
  try {
    const r2 = await callGeminiModel({ model: TIER2_MODEL, apiKey, prompt, fetchImpl });
    totalPromptTokens += r2.promptTokens;
    totalOutputTokens += r2.outputTokens;
    totalCostKrw += r2.costKrw;
    const parsed2 = extractJsonObject(r2.rawText);
    const v2 = validatePosConfig(parsed2);
    if (v2.ok) {
      attempts.push({ tier: 2, model: TIER2_MODEL, ok: true, costKrw: r2.costKrw });
      const brand = toBrandEngine(TIER2_MODEL, true);
      return {
        mode: 'gemini',
        modelUsed: TIER2_MODEL,
        brandEngine: brand.brandName,
        tierLabel: brand.tierLabel,
        escalated: true,
        promptTokens: totalPromptTokens,
        outputTokens: totalOutputTokens,
        tokenBucket: formatCoarseTokens(totalPromptTokens + totalOutputTokens),
        tokenCostKrw: Number(totalCostKrw.toFixed(4)),
        attempts,
        posConfig: parsed2,
      };
    }
    attempts.push({ tier: 2, model: TIER2_MODEL, ok: false, reason: v2.reason, costKrw: r2.costKrw });
  } catch (err) {
    attempts.push({ tier: 2, model: TIER2_MODEL, ok: false, reason: err.message });
  }

  // Fallback
  attempts.push({ tier: 0, model: 'local-heuristic', ok: true, reason: 'Gemini 1·2단계 실패 후 안전 폴백' });
  const brandFallback = toBrandEngine('local-heuristic', true);
  return {
    mode: 'heuristic_fallback',
    modelUsed: 'local-heuristic',
    brandEngine: brandFallback.brandName,
    tierLabel: brandFallback.tierLabel,
    escalated: true,
    promptTokens: totalPromptTokens,
    outputTokens: totalOutputTokens,
    tokenBucket: formatCoarseTokens(totalPromptTokens + totalOutputTokens),
    tokenCostKrw: Number(totalCostKrw.toFixed(4)),
    attempts,
    posConfig: baseline,
  };
}
