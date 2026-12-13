/**
 * Runtime configuration from the deployed /issuer-console.json (and, on the dev server only, URL parameters), as the
 * payments client reads /payments-client.json. Nothing here names a network: each signer's wallet is checked against
 * the chain's own address network.
 */
export interface ConsoleConfig {
  /** The Yano X node's API base, e.g. /api/v1 (proxied) or https://node.example/api/v1. */
  nodeUrl: string;
  /** The asset-payments chain id; empty picks the first hosted chain that answers payments/info. */
  chainId: string;
  /** Optional submit key for the asset-payments.issuer topic, sent to nodeUrl's origin only. */
  apiKey: string;
  /** Loads Yaci DevKit's CIP-30 wallet SDK (devnet only); the console's only request to another origin. */
  devkitWalletSdkUrl: string;
  /** Display label only. */
  networkLabel: string;
}

const DEFAULTS: ConsoleConfig = { nodeUrl: '/api/v1', chainId: '', apiKey: '', devkitWalletSdkUrl: '', networkLabel: '' };

export async function loadConfig(location: Location, allowUrlOverrides = import.meta.env.DEV): Promise<ConsoleConfig> {
  let file: Partial<ConsoleConfig> = {};
  try {
    const response = await fetch('issuer-console.json', { cache: 'no-store' });
    if (response.ok) file = (await response.json()) as Partial<ConsoleConfig>;
  } catch {
    // The defaults serve a proxied local node.
  }
  return resolveConfig(file, location.search, location.href, allowUrlOverrides);
}

export function resolveConfig(file: Partial<ConsoleConfig>, search: string, pageUrl: string,
                              allowUrlOverrides: boolean): ConsoleConfig {
  const config: ConsoleConfig = { ...DEFAULTS };
  for (const key of Object.keys(DEFAULTS) as (keyof ConsoleConfig)[]) {
    if (typeof file[key] === 'string') config[key] = file[key] as string;
  }
  const deployedNode = config.nodeUrl;
  const params = new URLSearchParams(search);
  if (params.get('chain')) config.chainId = params.get('chain')!;
  if (allowUrlOverrides) {
    if (params.get('node')) config.nodeUrl = params.get('node')!;
    if (params.get('devkit')) config.devkitWalletSdkUrl = params.get('devkit')!;
  }
  config.nodeUrl = config.nodeUrl.replace(/\/+$/, '');
  if (new URL(config.nodeUrl, pageUrl).origin !== new URL(deployedNode, pageUrl).origin) config.apiKey = '';
  return config;
}

export function loadScript(url: string): Promise<void> {
  return new Promise((resolve, reject) => {
    const script = document.createElement('script');
    script.src = url;
    script.onload = () => resolve();
    script.onerror = () => reject(new Error(`cannot load ${url}`));
    document.head.appendChild(script);
  });
}
