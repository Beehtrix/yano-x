import { describe, expect, it } from 'vitest';
import type { GatewayView } from './api';
import { EXIT_APP_DOCS_URL } from './config';
import { depositUnavailable, exitAppHref, hostedExitApp, manifestDigest } from './gateway';

const DIGEST = 'ab'.repeat(32);
const gateway = (over: Partial<GatewayView> = {}): GatewayView => ({ ready: true, unmet: {}, depositsOffered: true,
  roles: null, manifest: { digest: DIGEST, path: 'payments/deployment' }, ...over });

describe('the gateway section (ADR-072 D8)', () => {
  it('reads the manifest digest, and nothing from a node without one or with a malformed one', () => {
    expect(manifestDigest(gateway())).toBe(DIGEST);
    expect(manifestDigest(gateway({ manifest: { digest: DIGEST.toUpperCase(), path: 'p' } }))).toBe(DIGEST);
    expect(manifestDigest(gateway({ manifest: null }))).toBeNull();
    expect(manifestDigest(gateway({ manifest: { digest: 'zz', path: 'p' } }))).toBeNull();
    expect(manifestDigest(undefined)).toBeNull();
  });

  it('links the exit app with the digest as manifestPin, keeping the rest of the link', () => {
    expect(exitAppHref('https://exit.example/', DIGEST)).toBe(`https://exit.example/?manifestPin=${DIGEST}`);
    expect(exitAppHref('https://exit.example/app?builder=https%3A%2F%2Fb.example#top', DIGEST))
      .toBe(`https://exit.example/app?builder=https%3A%2F%2Fb.example&manifestPin=${DIGEST}#top`);
    expect(exitAppHref(`/exit/?manifestPin=${'cd'.repeat(32)}`, DIGEST)).toBe(`/exit/?manifestPin=${DIGEST}`);
    expect(exitAppHref('exit/', DIGEST)).toBe(`exit/?manifestPin=${DIGEST}`);
    expect(exitAppHref('//exit.example/app', DIGEST)).toBe(`//exit.example/app?manifestPin=${DIGEST}`);
    expect(exitAppHref('https://exit.example/', null)).toBe('https://exit.example/');
    // The default link is the exit app's documentation: no pin there, and no claim of one.
    expect(exitAppHref(EXIT_APP_DOCS_URL, DIGEST)).toBe(EXIT_APP_DOCS_URL);
    expect(hostedExitApp(EXIT_APP_DOCS_URL)).toBe(false);
    expect(exitAppHref('', DIGEST)).toBe('');
  });

  it('says why a gateway vault takes no deposit: not ready, or this node does not offer deposits yet', () => {
    expect(depositUnavailable({ ready: false, unmet: ['SHARDS_NOT_VERIFIED'], depositsEnabled: false }, gateway()))
      .toMatch(/not ready yet \(waiting for: SHARDS_NOT_VERIFIED\)/);
    expect(depositUnavailable({ ready: true, depositsEnabled: false },
      gateway({ depositsOffered: false, depositsNotOffered: 'reference scripts not verified' })))
      .toBe('This node does not offer deposits yet: reference scripts not verified.');
    // Offered, or not a gateway vault, or paused by its status: not this reason.
    expect(depositUnavailable({ ready: true, depositsEnabled: true }, gateway({ depositsOffered: false }))).toBeNull();
    expect(depositUnavailable({ depositsEnabled: false }, gateway({ depositsOffered: false }))).toBeNull();
    expect(depositUnavailable({ ready: true, depositsEnabled: false }, gateway())).toBeNull();
  });
});
