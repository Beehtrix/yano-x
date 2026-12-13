/**
 * ADR-072 D8: what the client takes from the node's gateway section. The node is the user's own organization's and is
 * trusted (ADR-072 §3); the client checks no readiness proof. It offers a deposit only where the node reports
 * depositsEnabled, says why when it does not, shows the deployment manifest's digest and links the exit app with that
 * digest as its manifestPin.
 */
import type { GatewayView, VaultView } from './api';
import { EXIT_APP_DOCS_URL } from './config';

const DIGEST = /^[0-9a-f]{64}$/;

/** The deployment manifest's digest this node serves, or null when it has none (or the value is malformed). */
export function manifestDigest(gateway: GatewayView | null | undefined): string | null {
  const digest = gateway?.manifest?.digest?.toLowerCase();
  return digest && DIGEST.test(digest) ? digest : null;
}

/** Whether the configured exit link is a hosted exit app, not the exit app's documentation (the default). */
export function hostedExitApp(exitAppUrl: string): boolean {
  return !!exitAppUrl && exitAppUrl !== EXIT_APP_DOCS_URL;
}

/**
 * The exit app link carrying the node's manifest digest as `manifestPin`: the exit app then refuses a builder serving
 * any other manifest. Only the query changes, so a relative link still resolves against this page. The documentation
 * link and a link without a digest are returned as configured.
 */
export function exitAppHref(exitAppUrl: string, digest: string | null): string {
  if (!hostedExitApp(exitAppUrl) || !digest) return exitAppUrl;
  const hashAt = exitAppUrl.indexOf('#');
  const hash = hashAt < 0 ? '' : exitAppUrl.slice(hashAt);
  const beforeHash = hashAt < 0 ? exitAppUrl : exitAppUrl.slice(0, hashAt);
  const queryAt = beforeHash.indexOf('?');
  const path = queryAt < 0 ? beforeHash : beforeHash.slice(0, queryAt);
  const params = new URLSearchParams(queryAt < 0 ? '' : beforeHash.slice(queryAt + 1));
  params.set('manifestPin', digest);
  return `${path}?${params.toString()}${hash}`;
}

/**
 * Why a gateway vault takes no deposit from this node, or null when that is not the reason (it is not a gateway vault,
 * or its status pauses deposits). A vault not yet ready names its unmet facts; a ready one this node does not offer
 * names the node's reason (its reference scripts are not verified yet).
 */
export function depositUnavailable(vault: Pick<VaultView, 'ready' | 'unmet' | 'depositsEnabled'> | undefined,
                                   gateway: GatewayView | null | undefined): string | null {
  if (!vault || vault.depositsEnabled || vault.ready === undefined) return null;
  if (!vault.ready) {
    const unmet = vault.unmet?.length ? ` (waiting for: ${vault.unmet.join(', ')})` : '';
    return `This vault is not ready yet${unmet}. The members finish its setup on Cardano first; until then no node `
      + 'offers it for deposits.';
  }
  if (gateway && !gateway.depositsOffered) {
    return `This node does not offer deposits yet${gateway.depositsNotOffered ? `: ${gateway.depositsNotOffered}` : ''}.`;
  }
  return null;
}
