import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

export class SessionStore {
  constructor(dataFile) {
    this.dataFile = dataFile;
    this.state = { sessions: {} };
    this._load();
  }

  _load() {
    try {
      if (fs.existsSync(this.dataFile)) {
        const raw = fs.readFileSync(this.dataFile, 'utf8');
        const parsed = JSON.parse(raw);
        if (parsed && typeof parsed === 'object' && parsed.sessions) {
          this.state = parsed;
          let patched = false;
          for (const s of Object.values(this.state.sessions)) {
            if (!s.accessToken) {
              s.accessToken = crypto.randomBytes(24).toString('hex');
              patched = true;
            }
          }
          if (patched) this._save();
        }
      }
    } catch {
      this.state = { sessions: {} };
    }
  }

  _save() {
    fs.mkdirSync(path.dirname(this.dataFile), { recursive: true });
    const tmp = `${this.dataFile}.tmp`;
    fs.writeFileSync(tmp, JSON.stringify(this.state, null, 2), 'utf8');
    fs.renameSync(tmp, this.dataFile);
  }

  _genCode() {
    const chars = '23456789ABCDEFGHJKLMNPQRSTUVWXYZ';
    for (let attempt = 0; attempt < 20; attempt++) {
      let body = '';
      const bytes = crypto.randomBytes(4);
      for (let i = 0; i < 4; i++) {
        body += chars[bytes[i] % chars.length];
      }
      const code = `CD-${body}`;
      if (!this.state.sessions[code]) return code;
    }
    return `CD-${Date.now().toString(36).slice(-4).toUpperCase()}`;
  }

  createSession({ storeName = '' } = {}) {
    const code = this._genCode();
    const now = new Date().toISOString();
    const session = {
      code,
      accessToken: crypto.randomBytes(24).toString('hex'),
      storeName: String(storeName || '').trim(),
      status: 'WAITING_SCAN', // WAITING_SCAN -> SCANNED -> PAID -> PROVISIONED
      createdAt: now,
      updatedAt: now,
      scan: null, // { uploadedAt, stages, report }
      payments: [], // [{ orderId, paidAt, modules, addonLte, amountPaid, isUpgrade }]
      paidModules: [],
      paidAmountTotal: 0,
      hasLte: false,
      entitlement: { serving: false, kds: false, voice: false, tablet: false, addonLte: false },
      licenseKey: null,
      tokenLedger: {
        creditKrw: 0,
        spentKrw: 0,
        remainingKrw: 0,
        internalWholesaleCostKrw: 0,
        usageLogs: [],
        topupLogs: [],
      },
      provision: null, // { provisionedAt, mode, modelUsed, escalated, tokenCostKrw, posConfig }
    };
    this.state.sessions[code] = session;
    this._save();
    return session;
  }

  getSession(code) {
    if (!code) return null;
    const norm = String(code).trim().toUpperCase();
    return this.state.sessions[norm] || null;
  }

  findLatestWaitingSession() {
    const list = Object.values(this.state.sessions)
      .filter((s) => s.status === 'WAITING_SCAN' || s.status === 'SCANNED')
      .sort((a, b) => String(b.updatedAt).localeCompare(String(a.updatedAt)));
    return list[0] || null;
  }

  attachScan(requestedCode, payload) {
    let session = this.getSession(requestedCode);
    let autoMatched = false;
    if (!session && (!requestedCode || !String(requestedCode).trim())) {
      session = this.findLatestWaitingSession();
      autoMatched = Boolean(session);
    }
    if (!session) {
      session = this.createSession();
      autoMatched = true;
    }

    const report = payload?.report || {};
    const stages = payload?.stages || {};
    const now = new Date().toISOString();
    session.scan = {
      uploadedAt: now,
      report,
      stages,
    };
    if (session.status === 'WAITING_SCAN') {
      session.status = 'SCANNED';
    }
    session.updatedAt = now;
    this._save();
    return { session, autoMatched };
  }

  recordCheckout(code, quote, { storeName = '' } = {}) {
    const session = this.getSession(code);
    if (!session) return null;
    const now = new Date().toISOString();
    const orderId = `ORD-${Date.now().toString(36).toUpperCase()}-${crypto.randomBytes(2).toString('hex').toUpperCase()}`;

    if (storeName && String(storeName).trim()) {
      session.storeName = String(storeName).trim();
    }

    const payment = {
      orderId,
      paidAt: now,
      modules: quote.selectedModules,
      newlyAddedModules: quote.newlyAddedModules,
      addonLte: quote.addonLte,
      amountPaid: quote.totalDueNow,
      upgradeDelta: quote.upgradeDelta,
      monthlyAddonPrice: quote.monthlyAddonPrice,
      discountPercent: quote.discountPercent,
      isUpgrade: quote.isUpgrade,
    };
    session.payments.push(payment);
    session.paidModules = quote.selectedModules;
    session.paidAmountTotal += quote.upgradeDelta;
    session.hasLte = quote.addonLte;
    session.entitlement = quote.entitlement;
    if (!session.licenseKey) {
      session.licenseKey = `LIC-${session.code.replace('CD-', '')}-${crypto.randomBytes(4).toString('hex').toUpperCase()}`;
    }

    // AI 초기 크레딧 적립
    const addedCredit = quote.aiInitialCreditKrw || 0;
    session.tokenLedger.creditKrw += addedCredit;
    session.tokenLedger.remainingKrw = Math.max(
      0,
      Number((session.tokenLedger.creditKrw - session.tokenLedger.spentKrw).toFixed(2))
    );

    if (session.status === 'SCANNED' || session.status === 'WAITING_SCAN') {
      session.status = 'PAID';
    }
    session.updatedAt = now;
    this._save();
    return { session, payment };
  }

  recordProvision(code, result, { task = 'initial_setup', requestNote = '' } = {}) {
    const session = this.getSession(code);
    if (!session) return null;
    const now = new Date().toISOString();

    const wholesaleCostKrw = Number(result.tokenCostKrw || 0);
    const retailChargeKrw = Number(result.retailChargeKrw || 0);

    session.tokenLedger.internalWholesaleCostKrw = Number(
      ((session.tokenLedger.internalWholesaleCostKrw || 0) + wholesaleCostKrw).toFixed(4)
    );
    session.tokenLedger.spentKrw = Number(((session.tokenLedger.spentKrw || 0) + retailChargeKrw).toFixed(2));
    session.tokenLedger.remainingKrw = Math.max(
      0,
      Number(((session.tokenLedger.creditKrw || 0) - session.tokenLedger.spentKrw).toFixed(2))
    );
    session.tokenLedger.usageLogs.push({
      at: now,
      task,
      requestNote,
      brandEngine: result.brandEngine || 'Hydrogen',
      tierLabel: result.tierLabel || '표준 AI 엔진',
      tokenBucket: result.tokenBucket || '1k+',
      retailChargeKrw,
      includedInPurchase: task === 'initial_setup',
      internal: {
        mode: result.mode,
        model: result.modelUsed,
        escalated: Boolean(result.escalated),
        promptTokens: result.promptTokens || 0,
        outputTokens: result.outputTokens || 0,
        wholesaleCostKrw,
        attempts: result.attempts || [],
      },
    });

    session.provision = {
      provisionedAt: now,
      task,
      brandEngine: result.brandEngine || 'Hydrogen',
      tierLabel: result.tierLabel || '표준 AI 엔진',
      tokenBucket: result.tokenBucket || '1k+',
      retailChargeKrw,
      includedInPurchase: task === 'initial_setup',
      mode: result.mode,
      modelUsed: result.modelUsed,
      escalated: Boolean(result.escalated),
      promptTokens: result.promptTokens || 0,
      outputTokens: result.outputTokens || 0,
      tokenCostKrw: wholesaleCostKrw,
      posConfig: result.posConfig,
    };
    session.status = 'PROVISIONED';
    session.updatedAt = now;
    this._save();
    return session;
  }

  recordTopup(code, { amountKrw, donate = false } = {}) {
    const session = this.getSession(code);
    if (!session) return null;
    const amt = Number(amountKrw || 0);
    if (![2000, 3000, 5000].includes(amt)) {
      const err = new Error('충전 금액은 2,000원, 3,000원, 5,000원 단위만 지원합니다.');
      err.statusCode = 400;
      throw err;
    }
    const now = new Date().toISOString();
    if (!Array.isArray(session.tokenLedger.topupLogs)) {
      session.tokenLedger.topupLogs = [];
    }
    const entry = {
      topupId: `TOP-${Date.now().toString(36).toUpperCase()}-${crypto.randomBytes(2).toString('hex').toUpperCase()}`,
      at: now,
      amountKrw: amt,
      donate: Boolean(donate),
      expiresAt: null, // 무기한 이월
    };
    session.tokenLedger.topupLogs.push(entry);
    session.tokenLedger.creditKrw = Number(((session.tokenLedger.creditKrw || 0) + amt).toFixed(2));
    session.tokenLedger.remainingKrw = Math.max(
      0,
      Number((session.tokenLedger.creditKrw - (session.tokenLedger.spentKrw || 0)).toFixed(2))
    );
    session.updatedAt = now;
    this._save();
    return { session, topup: entry };
  }

  findByLicenseKey(licenseKey) {
    const key = String(licenseKey || '').trim().toUpperCase();
    if (!key) return null;
    return Object.values(this.state.sessions).find((s) => String(s.licenseKey || '').toUpperCase() === key) || null;
  }

  listRecent(limit = 10) {
    return Object.values(this.state.sessions)
      .sort((a, b) => String(b.updatedAt).localeCompare(String(a.updatedAt)))
      .slice(0, limit);
  }
}
