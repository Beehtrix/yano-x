import { afterEach, describe, expect, it, vi } from 'vitest';
import { loadConfig, resolveConfig } from './config';

describe('configuration', () => {
  const PIN = 'AB'.repeat(32);

  it('takes the builder from the file, then a saved choice, then ?builder= when the site pins the manifest', () => {
    expect(resolveConfig({ builderUrl: 'https://b.example/' }, '', null)).toMatchObject({ builderUrl: 'https://b.example',
      builderSource: 'file', manifestPin: null });
    expect(resolveConfig({}, '', 'http://localhost:8787').builderSource).toBe('saved');
    expect(resolveConfig({ manifestPin: PIN }, '?builder=https://other.example', 'http://x.example'))
      .toMatchObject({ builderUrl: 'https://other.example', builderSource: 'url', manifestPin: PIN.toLowerCase() });
  });

  it('ignores ?builder= when the site pins no manifest, and remembers it was asked for', () => {
    const config = resolveConfig({ builderUrl: 'https://b.example' }, '?builder=https://evil.example', null);
    expect(config).toMatchObject({ builderUrl: 'https://b.example', builderSource: 'file',
      ignoredBuilderUrl: 'https://evil.example' });
    // A saved or typed override is still used (the page shows a warning for it).
    expect(resolveConfig({}, '?builder=https://evil.example', 'https://mine.example')).toMatchObject({
      builderUrl: 'https://mine.example', builderSource: 'saved', ignoredBuilderUrl: 'https://evil.example' });
  });

  it('defaults the fee cap to 10 ADA and never lets the file raise it above 25 ADA', () => {
    expect(resolveConfig({}, '', null).maxFeeLovelace).toBe(10_000_000n);
    expect(resolveConfig({ maxFeeLovelace: '3000000' }, '', null).maxFeeLovelace).toBe(3_000_000n);
    expect(resolveConfig({ maxFeeLovelace: 90_000_000 }, '', null).maxFeeLovelace).toBe(25_000_000n);
  });

  it('reads a link\'s ?manifestPin= as an extra pin that never enables ?builder=', () => {
    const link = resolveConfig({ builderUrl: 'https://b.example' },
      `?manifestPin=${PIN}&builder=https://evil.example`, null);
    expect(link).toMatchObject({ builderUrl: 'https://b.example', builderSource: 'file', manifestPin: null,
      linkPin: PIN.toLowerCase(), ignoredBuilderUrl: 'https://evil.example' });
    expect(resolveConfig({ manifestPin: 'ef'.repeat(32) }, `?manifestPin=${PIN}`, null)).toMatchObject({
      manifestPin: 'ef'.repeat(32), linkPin: PIN.toLowerCase() });
    expect(resolveConfig({}, '', null).linkPin).toBeNull();
  });

  it('refuses a builder URL that is not http(s)', () => {
    expect(() => resolveConfig({ manifestPin: PIN }, '?builder=javascript:alert(1)', null)).toThrow(/http/);
    expect(() => resolveConfig({}, '', 'javascript:alert(1)')).toThrow(/http/);
  });
});

describe('loading exit-app.json (item 32)', () => {
  const PIN = 'cd'.repeat(32);
  const serve = (answer: () => Promise<Response>) => vi.stubGlobal('fetch', vi.fn(answer));
  afterEach(() => vi.unstubAllGlobals());

  it('takes the pin and the fee cap from a loaded file', async () => {
    serve(async () => new Response(JSON.stringify({ manifestPin: PIN, maxFeeLovelace: '1000000' })));
    expect(await loadConfig({ search: '' })).toMatchObject({ manifestPin: PIN, maxFeeLovelace: 1_000_000n });
    // A link whose ?builder= is unusable keeps its pin.
    expect(await loadConfig({ search: `?builder=javascript:x&manifestPin=${'ef'.repeat(32)}` })).toMatchObject({
      manifestPin: PIN, linkPin: 'ef'.repeat(32), builderSource: 'file' });
  });

  it('fails, never falling back to an empty configuration, on a fetch error, non-OK answer or bad JSON', async () => {
    serve(async () => {
      throw new TypeError('network down');
    });
    await expect(loadConfig({ search: '' })).rejects.toThrow(/could not be fetched.*network down/);
    serve(async () => new Response('missing', { status: 404 }));
    await expect(loadConfig({ search: '' })).rejects.toThrow(/HTTP 404/);
    serve(async () => new Response('oops', { status: 500 }));
    await expect(loadConfig({ search: '' })).rejects.toThrow(/HTTP 500/);
    serve(async () => new Response('{"manifestPin": '));
    await expect(loadConfig({ search: '' })).rejects.toThrow(/not valid JSON/);
    for (const body of ['null', '[]', '"x"']) {
      serve(async () => new Response(body));
      await expect(loadConfig({ search: '' })).rejects.toThrow(/not a JSON object/);
    }
  });
});
