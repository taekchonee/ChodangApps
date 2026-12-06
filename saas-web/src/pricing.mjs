export const MODULES = [
  {
    id: 'serving',
    step: 1,
    name: '1단계 · 서빙 매니저',
    shortName: '서빙 매니저',
    desc: '포스 테이블 오버레이, 서빙 순번·깜박임, 영수증 자동 생략',
    price: 99000,
    minGrade: 'GRADE_B',
  },
  {
    id: 'kds',
    step: 2,
    name: '2단계 · 주방 KDS & 스피커',
    shortName: '주방 KDS',
    desc: '주방 조리순서판, 묶음 조리, 블루투스 스피커 자동 감시',
    price: 99000,
    minGrade: 'GRADE_B',
  },
  {
    id: 'voice',
    step: 3,
    name: '3단계 · 홀↔주방 음성·무전',
    shortName: '음성·무전',
    desc: '이어폰 무전 워키토키, 말로 하는 자동 주문·결제',
    price: 129000,
    minGrade: 'GRADE_A',
  },
  {
    id: 'tablet',
    step: 4,
    name: '4단계 · 테이블 셀프 주문',
    shortName: '테이블 태블릿',
    desc: '손님용 태블릿 메뉴판, 품절 관리, 조리시간 자동 학습',
    price: 129000,
    minGrade: 'GRADE_A',
  },
];

export const MODULE_MAP = Object.fromEntries(MODULES.map((m) => [m.id, m]));

export const ADDON_LTE = {
  id: 'addonLte',
  name: '외부 LTE 원격 접속 (선택 · 월정액)',
  desc: '매장 밖에서도 실시간 매출·주문 확인 및 원격 알림 수신',
  price: 9900,
};

export const BUNDLE_DISCOUNT_RATES = {
  0: 0,
  1: 0,
  2: 0.1,
  3: 0.15,
  4: 0.25,
};

export function normalizeModules(list) {
  const valid = new Set();
  for (const id of Array.isArray(list) ? list : []) {
    if (MODULE_MAP[id]) valid.add(id);
  }
  return MODULES.map((m) => m.id).filter((id) => valid.has(id));
}

/**
 * 묶음 할인 + 기존 결제분 100% 차감(차액 업그레이드) 견적 계산
 */
export function calculateQuote({
  selectedModules = [],
  addonLte = false,
  alreadyPaidModules = [],
  alreadyPaidAmount = 0,
  alreadyHasLte = false,
  grade = 'NOT_SCANNED',
} = {}) {
  const owned = normalizeModules(alreadyPaidModules);
  const requested = normalizeModules(selectedModules);
  const combinedSet = new Set([...owned, ...requested]);
  const combinedModules = MODULES.map((m) => m.id).filter((id) => combinedSet.has(id));
  const newlyAddedModules = combinedModules.filter((id) => !owned.includes(id));

  const blocked = grade === 'GRADE_C';
  const warnings = [];
  if (blocked) {
    warnings.push('이 포스기는 화면 구조 인식이 어려워(Grade C) 결제를 진행할 수 없습니다.');
  } else if (grade === 'GRADE_B') {
    const restricted = combinedModules.filter((id) => MODULE_MAP[id].minGrade === 'GRADE_A');
    if (restricted.length > 0) {
      warnings.push(
        `현재 포스기는 Grade B로 ${restricted.map((id) => MODULE_MAP[id].shortName).join(', ')} 기능은 제한될 수 있습니다.`
      );
    }
  }

  const listPrice = combinedModules.reduce((sum, id) => sum + MODULE_MAP[id].price, 0);
  const discountRate = BUNDLE_DISCOUNT_RATES[combinedModules.length] ?? 0;
  const discountAmount = Math.round(listPrice * discountRate);
  const bundlePrice = listPrice - discountAmount;

  const paidCredit = Math.min(Math.max(0, Number(alreadyPaidAmount) || 0), bundlePrice);
  const upgradeDelta = Math.max(0, bundlePrice - paidCredit);

  const lteAddedNow = Boolean(addonLte) && !alreadyHasLte;
  const monthlyAddonPrice = lteAddedNow ? ADDON_LTE.price : 0;
  const totalDueNow = upgradeDelta + monthlyAddonPrice;

  const isUpgrade = owned.length > 0 && (newlyAddedModules.length > 0 || lteAddedNow);

  return {
    grade,
    blocked,
    warnings,
    ownedModules: owned,
    selectedModules: combinedModules,
    newlyAddedModules,
    addonLte: Boolean(addonLte) || Boolean(alreadyHasLte),
    lteAddedNow,
    moduleCount: combinedModules.length,
    listPrice,
    discountRate,
    discountPercent: Math.round(discountRate * 100),
    discountAmount,
    bundlePrice,
    alreadyPaidAmount: paidCredit,
    upgradeDelta,
    monthlyAddonPrice,
    totalDueNow,
    isUpgrade,
    aiInitialCreditKrw: totalDueNow > 0 ? Math.max(2000, Math.round(totalDueNow * 0.05)) : 0,
    entitlement: {
      serving: combinedModules.includes('serving'),
      kds: combinedModules.includes('kds'),
      voice: combinedModules.includes('voice'),
      tablet: combinedModules.includes('tablet'),
      addonLte: Boolean(addonLte) || Boolean(alreadyHasLte),
    },
  };
}
