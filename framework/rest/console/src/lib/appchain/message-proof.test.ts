import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { decodeFinalizedBlockEntry, verifyMessageAgainstBlockEntry,
  verifyMessageInclusionProof, type BrowserMessageInclusionProof } from './message-proof';

interface Vectors {
  treeId: string;
  leafCount: number;
  messagesRoot: string;
  vectors: Array<{ index: number; messageId: string; siblings: string[] }>;
}

describe('ADR-037 browser message proof vectors', () => {
  const document = JSON.parse(readFileSync(resolve(process.cwd(),
    'test-vectors/adr037-message-proof-v1.json'), 'utf8')) as Vectors;

  it('verifies every shared odd-tree path and rejects mutations', () => {
    for (const vector of document.vectors) {
      const proof: BrowserMessageInclusionProof = {
        schemaVersion: 1,
        treeId: document.treeId,
        chainId: 'vectors',
        blockHeight: 1,
        blockHash: '00'.repeat(32),
        messagesRoot: document.messagesRoot,
        messageId: vector.messageId,
        messageIndex: vector.index,
        leafCount: document.leafCount,
        siblings: vector.siblings
      };
      expect(verifyMessageInclusionProof(proof)).toBe(true);
      expect(verifyMessageInclusionProof({ ...proof, messagesRoot: `00${proof.messagesRoot.slice(2)}` }))
        .toBe(false);
      expect(verifyMessageInclusionProof({ ...proof, siblings: [
        `00${proof.siblings[0].slice(2)}`, ...proof.siblings.slice(1)
      ] })).toBe(false);
    }
  });

  it('strictly decodes the block entry and binds its message root and count', () => {
    const vector = document.vectors[0];
    const proof: BrowserMessageInclusionProof = {
      schemaVersion: 1, treeId: document.treeId, chainId: 'vectors', blockHeight: 7,
      blockHash: '00'.repeat(32), messagesRoot: document.messagesRoot,
      messageId: vector.messageId, messageIndex: vector.index,
      leafCount: document.leafCount, siblings: vector.siblings
    };
    const zero = '00'.repeat(32);
    const parent = '11'.repeat(32);
    const encoded = `8701` + `5820${document.messagesRoot}05` + `5820${zero}00` + `1b0000018bcfe56800` + `5820${parent}`;
    const entry = decodeFinalizedBlockEntry(encoded);
    expect(entry.messageCount).toBe(5);
    expect(entry.timestampMs).toBe(1_700_000_000_000);
    expect(entry.parentStateRoot).toBe(parent);
    expect(verifyMessageAgainstBlockEntry(proof, entry)).toBe(true);
    expect(verifyMessageAgainstBlockEntry(proof, { ...entry, messageCount: 4 })).toBe(false);
    expect(verifyMessageAgainstBlockEntry(proof, { ...entry, messagesRoot: zero })).toBe(false);
    // The four-field record with a height is not an entry.
    expect(() => decodeFinalizedBlockEntry(`8401075820${document.messagesRoot}05`)).toThrow(/seven-field/);
    expect(() => decodeFinalizedBlockEntry(encoded.replace(`${document.messagesRoot}05`,
      `${document.messagesRoot}1805`))).toThrow(/canonical/);
    expect(() => decodeFinalizedBlockEntry(`${encoded}00`)).toThrow(/Invalid/);
    expect(() => decodeFinalizedBlockEntry(encoded.replace(`5820${zero}00`, `5820${parent}00`)))
      .toThrow(/Invalid/);
  });

  it('decodes the independent ADR-071 entry vectors', () => {
    const entries = JSON.parse(readFileSync(resolve(process.cwd(),
      '../../../framework/api/src/test/resources/adr071/entry-vectors-v1.json'), 'utf8')) as {
      vectors: Array<{ entry: string; messagesRoot: string; messageCount: number; outcomesRoot: string;
        outcomeCount: number; timestampMs: number; parentStateRoot: string }> };
    for (const vector of entries.vectors) {
      const entry = decodeFinalizedBlockEntry(vector.entry);
      expect(entry).toEqual({ schemaVersion: 1, messagesRoot: vector.messagesRoot,
        messageCount: vector.messageCount, outcomesRoot: vector.outcomesRoot, outcomeCount: vector.outcomeCount,
        timestampMs: vector.timestampMs, parentStateRoot: vector.parentStateRoot });
    }
  });
});
