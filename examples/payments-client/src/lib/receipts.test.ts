import { describe, expect, it } from 'vitest';
import { RECEIPT_VECTORS as V } from '../test/receiptVectors';
import { ApiError, type ReceiptView } from './api';
import { fromHex } from './hex';
import { anchorDatumRoot, authenticateRoot, checkReceipt, decodeReceiptBody, verdictBadge, notIndexedText, receiptBundle, receiptErrorText, receiptSource,
  rootText, verifyReceiptBundle, type ReceiptProofBundle } from './receipts';

const clone = <T>(value: T): T => JSON.parse(JSON.stringify(value)) as T;
const entry = (i: number) => V.receipts[i];
const flipLast = (hex: string): string =>
  hex.slice(0, -2) + (parseInt(hex.slice(-2), 16) ^ 1).toString(16).padStart(2, '0');

describe('receipts (ADR-059 D14)', () => {
  it('shows the verified body of every receipt, anchored, never claiming an L1 check', () => {
    for (const e of V.receipts) {
      const check = checkReceipt(e.intentId, V.source, e.response);
      expect(check.ok, check.text).toBe(true);
      if (!check.ok) continue;
      expect(check.receipt.intentId).toBe(e.receipt.intentId);
      expect(check.receipt.outcome).toBe(e.receipt.outcome);
      expect(check.receipt.reason).toBe(e.receipt.reason);
      expect(check.receipt.amount.toString()).toBe(e.receipt.amount);
      expect(check.receipt.assetUnit).toBe(e.receipt.assetUnit);
      expect(check.receipt.height).toBe(BigInt(e.receipt.height));
      expect(check.root.kind).toBe('anchored');
      // E5: a consistent proof under the node's root is not an authenticated root.
      expect(check.proofValid).toBe(true);
      expect(check.authority.source).toBe('node');
      expect(verdictBadge(check)).toBe('Proof valid — root reported by node');
      expect(rootText(check)).toMatch(/has not read that anchor on L1/);
    }
    expect(V.receipts.some((e) => e.receipt.outcome === 'REJECTED')).toBe(true);
  });

  it('binds the expected source from the chain, not the answer', () => {
    expect(receiptSource({})).toBe('asset-payments');
    expect(receiptSource({ componentId: 'payments' })).toBe('payments');
    const e = entry(0);
    expect(checkReceipt(e.intentId, 'payments', e.response).ok).toBe(false);
    const relabelled = clone(e.response);
    relabelled.source = 'payments';
    expect(checkReceipt(e.intentId, 'payments', relabelled).ok).toBe(false);
  });

  it('refuses another intent, a disagreeing view, and a root the answer does not name', () => {
    const e = entry(1);
    expect(checkReceipt(entry(2).intentId, V.source, e.response).text).toMatch(/another intent/);
    const shown = clone(e.response);
    shown.receipt!.outcome = 'REJECTED';
    shown.receipt!.reason = 'INSUFFICIENT_BALANCE';
    expect(checkReceipt(e.intentId, V.source, shown).text).toMatch(/disagree/);
    const moved = clone(e.response);
    moved.root!.stateRoot = 'ff'.repeat(32);
    moved.root!.anchor!.stateRoot = 'ff'.repeat(32);
    expect(checkReceipt(e.intentId, V.source, moved).ok).toBe(false);
    const anchor = clone(e.response);
    anchor.root!.anchor!.stateRoot = 'ee'.repeat(32);
    expect(checkReceipt(e.intentId, V.source, anchor).text).toMatch(/anchor reference/);
    const committed = clone(e.response);
    committed.root = { kind: 'committed', label: 'committed, not anchored', height: committed.root!.height,
      stateRoot: committed.root!.stateRoot };
    const relabel = checkReceipt(e.intentId, V.source, committed);
    expect(relabel.ok && relabel.root.kind).toBe('committed');
    expect(relabel.ok && rootText(relabel)).toMatch(/committed, not anchored/);
  });

  it('refuses each tampered proof field', () => {
    const e = entry(4);
    for (const change of [
      (p: NonNullable<ReceiptView['proof']>) => { p.count += 1; },
      (p: NonNullable<ReceiptView['proof']>) => { p.recordCborHex = flipLast(p.recordCborHex); },
      (p: NonNullable<ReceiptView['proof']>) => { p.stateProofWireHex = flipLast(p.stateProofWireHex); },
      (p: NonNullable<ReceiptView['proof']>) => { p.merklePath = p.merklePath.slice(1); },
    ]) {
      const view = clone(e.response);
      change(view.proof!);
      expect(checkReceipt(e.intentId, V.source, view).ok).toBe(false);
    }
  });

  it('refuses a record whose inner intent differs from its lookup key', () => {
    const m = V.innerMismatch;
    const view = { intentId: m.intentId, found: true, source: V.source, committed: { height: 4,
      stateRoot: m.trustedRoot }, root: { kind: 'committed', label: '', height: m.proof.stateHeight,
      stateRoot: m.trustedRoot }, proof: m.proof } as ReceiptView;
    const check = checkReceipt(m.intentId, V.source, view);
    expect(check.ok).toBe(false);
    expect(check.text).toMatch(/another intent's receipt/);
  });

  it('decodes the ReceiptV1 body strictly', () => {
    const body = decodeReceiptBody(fromHex(entry(5).bodyHex));
    expect(body.outcome).toBe('REJECTED');
    expect(body.reason).not.toBe('');
    expect(() => decodeReceiptBody(fromHex(`${entry(5).bodyHex}00`))).toThrow();
  });

  it('explains NOT_INDEXED and the error statuses', () => {
    expect(V.notIndexed.status).toBe('NOT_INDEXED');
    expect(notIndexedText(V.notIndexed)).toMatch(/not proof that none exists/);
    expect(notIndexedText({ ...V.notIndexed, used: true })).toMatch(/was decided/);
    // E15: never "not executed".
    expect(notIndexedText(V.notIndexed)).toMatch(/Historical outcome unavailable/);
    expect(notIndexedText(V.notIndexed)).not.toMatch(/not executed|was not executed/);
    for (const code of ['PRUNED', 'STATE_PRUNED', 'NO_ROOT', 'NOT_IN_ROOT', 'INTEGRITY']) {
      expect(receiptErrorText(new ApiError(code === 'INTEGRITY' ? 500 : 410, code, 'x'))).toMatch(new RegExp(`^${code}`));
    }
    expect(receiptErrorText(new Error('down'))).toMatch(/down/);
  });

  it('saves a proof that verifies against its own anchor, and nothing else', () => {
    const e = entry(3);
    const check = checkReceipt(e.intentId, V.source, e.response);
    if (!check.ok) throw new Error(check.text);
    const bundle: ReceiptProofBundle = JSON.parse(JSON.stringify(receiptBundle(V.chainId, V.source, e.response,
      check)));
    expect(JSON.stringify(bundle)).not.toMatch(/seed|signingKey|apiKey|privateKey/i);
    const again = verifyReceiptBundle(bundle, { chainId: V.chainId, source: V.source });
    expect(again.ok, again.text).toBe(true);
    expect(again.ok && again.receipt.outcome).toBe('ACCEPTED');
    expect(verifyReceiptBundle(bundle, { chainId: 'other' }).ok).toBe(false);
    expect(verifyReceiptBundle({ ...bundle, proof: { ...bundle.proof, ordinal: bundle.proof.ordinal + 1 } }).ok)
      .toBe(false);
    expect(verifyReceiptBundle({ ...bundle, intentId: entry(2).intentId }).ok).toBe(false);
    expect(verifyReceiptBundle({ ...bundle, root: { ...bundle.root, stateRoot: '00'.repeat(32) } }).ok).toBe(false);
    expect(verifyReceiptBundle({ format: 'other' }).ok).toBe(false);
  });
});

describe('receipt bodies at the Java codec limits (E25)', () => {
  it('agrees with ReceiptV1.decode on every vector', () => {
    expect(V.receiptBodies.length).toBeGreaterThan(15);
    for (const c of V.receiptBodies) {
      let valid = true;
      try {
        decodeReceiptBody(fromHex(c.bodyHex));
      } catch {
        valid = false;
      }
      expect(valid, c.name).toBe(c.valid);
    }
  });
});

describe('the anchored root on L1 (E5)', () => {
  const e = V.receipts[2];
  const TOKEN = `${'ab'.repeat(28)}74687265616421`;
  const pins = { chainId: V.chainId, genesisId: 'cd'.repeat(32), threadUnit: TOKEN };
  const enc = new TextEncoder();
  const bstr = (bytes: Uint8Array) => {
    const head = bytes.length < 24 ? [0x40 | bytes.length] : [0x58, bytes.length];
    return Uint8Array.from([...head, ...bytes]);
  };
  /** Constr 0 [2, chain id, genesis, app, profile, fingerprint, height, block hash, root, [], 1, time]. */
  const datum = (height: number, root: string, chainId = V.chainId) => {
    const parts = [Uint8Array.of(0xd8, 0x79, 0x8c, 0x02), bstr(enc.encode(chainId)), bstr(fromHex(pins.genesisId)),
      bstr(enc.encode('asset-payments')), bstr(enc.encode('mpf-blake2b256-v1')), bstr(new Uint8Array(32)),
      Uint8Array.of(0x18, height), bstr(new Uint8Array(32)), bstr(fromHex(root)), Uint8Array.of(0x80, 0x01, 0x00)];
    return parts.map((p) => Array.from(p, (b) => b.toString(16).padStart(2, '0')).join('')).join('');
  };
  const l1 = (outputs: unknown[]) => (async () => new Response(JSON.stringify({ outputs }))) as unknown as typeof fetch;
  const base = () => {
    const check = checkReceipt(e.intentId, V.source, e.response);
    if (!check.ok) throw new Error(check.text);
    return check;
  };

  it('reads this chain\'s anchor datum', () => {
    expect(anchorDatumRoot(datum(V.rootHeight, V.trustedRoot), pins)).toEqual({ height: BigInt(V.rootHeight),
      stateRoot: V.trustedRoot });
    expect(anchorDatumRoot(datum(V.rootHeight, V.trustedRoot, 'other'), pins)).toBeNull();
    expect(anchorDatumRoot('d87a80', pins)).toBeNull();
  });

  it('says "Verified on L1" only when the thread output on L1 names this root', async () => {
    const good = [{ amount: [{ unit: 'lovelace', quantity: '2000000' }, { unit: TOKEN, quantity: '1' }],
      inline_datum: datum(V.rootHeight, V.trustedRoot) }];
    const authenticated = await authenticateRoot(base(), 'http://l1', pins, l1(good));
    expect(authenticated.authority.source).toBe('l1');
    expect(verdictBadge(authenticated)).toBe('Verified on L1');
    for (const outputs of [
      [{ ...good[0], amount: [{ unit: 'lovelace', quantity: '2' }] }],
      [{ ...good[0], inline_datum: datum(V.rootHeight, 'ee'.repeat(32)) }],
      [{ ...good[0], inline_datum: datum(V.rootHeight - 1, V.trustedRoot) }],
    ]) {
      const stayed = await authenticateRoot(base(), 'http://l1', pins, l1(outputs));
      expect(stayed.authority.source).toBe('node');
      expect(verdictBadge(stayed)).toBe('Proof valid — root reported by node');
    }
    expect((await authenticateRoot(base(), '', pins, l1(good))).authority.text).toMatch(/configured/);
    const down = (async () => { throw new Error('offline'); }) as unknown as typeof fetch;
    expect((await authenticateRoot(base(), 'http://l1', pins, down)).authority.text).toMatch(/offline/);
  });

  it('a saved bundle re-resolves its own anchor on L1', async () => {
    const check = base();
    const bundle = JSON.parse(JSON.stringify(receiptBundle(V.chainId, V.source, e.response, check)));
    const again = verifyReceiptBundle(bundle);
    if (!again.ok) throw new Error(again.text);
    const good = [{ amount: [{ unit: TOKEN, quantity: '1' }], inline_datum: datum(V.rootHeight, V.trustedRoot) }];
    expect((await authenticateRoot(again, 'http://l1', pins, l1(good))).authority.source).toBe('l1');
  });
});
