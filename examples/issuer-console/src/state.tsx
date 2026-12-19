/**
 * The console's state: configuration and chain (read once), the chain info (polled), the CIP-30 wallets the browser
 * offers, the signing session in progress, and the commands this browser submitted. Reads go through TanStack Query.
 */
import { useQuery } from '@tanstack/react-query';
import {
  createContext, useCallback, useContext, useEffect, useMemo, useState, type Dispatch, type ReactNode,
  type SetStateAction
} from 'react';
import { discoverChain, IssuerApi, type Info } from './lib/api';
import { loadConfig, loadScript, type ConsoleConfig } from './lib/config';
import { errorMessage, setNodeRefusals } from './lib/errors';
import { loadHistory, saveHistory, type SubmittedCommand } from './lib/history';
import type { SigningRequest } from './lib/signing';
import { installedWallets, type WalletDescriptor } from './lib/wallet';

interface ConsoleValue {
  config: ConsoleConfig | undefined;
  api: IssuerApi | undefined;
  info: Info | undefined;
  bootError: string | null;
  wallets: WalletDescriptor[];
  rescanWallets: () => void;
  walletSdkError: string | null;
  /** The command being signed, if any. */
  session: SigningRequest | null;
  /** Accepts an update function, so a merge applies to the latest session. */
  setSession: Dispatch<SetStateAction<SigningRequest | null>>;
  history: SubmittedCommand[];
  remember: (command: SubmittedCommand) => void;
  now: number;
}

const ConsoleContext = createContext<ConsoleValue | null>(null);

export function useConsole(): ConsoleValue {
  const value = useContext(ConsoleContext);
  if (!value) throw new Error('ConsoleProvider missing');
  return value;
}

export function ConsoleProvider({ children }: { children: ReactNode }) {
  const config = useQuery({ queryKey: ['config'], queryFn: () => loadConfig(window.location), staleTime: Infinity });
  const chain = useQuery({
    queryKey: ['chain', config.data?.nodeUrl, config.data?.chainId],
    queryFn: async () => {
      const cfg = config.data!;
      return new IssuerApi(cfg.nodeUrl, cfg.chainId || await discoverChain(cfg.nodeUrl, cfg.apiKey), cfg.apiKey);
    },
    enabled: !!config.data,
    staleTime: Infinity,
    retry: 1,
  });
  const api = chain.data;
  const infoQuery = useQuery({ queryKey: ['info', api?.chainId], queryFn: () => api!.info(), enabled: !!api,
    refetchInterval: 5_000, retry: 1 });
  const info = infoQuery.data;
  // The node's plain words for refusal codes; the console's own table stays the fallback.
  const refusals = useQuery({ queryKey: ['refusal-codes', api?.chainId], queryFn: () => api!.refusalCodes(),
    enabled: !!api, staleTime: Infinity, retry: false });
  useEffect(() => setNodeRefusals(refusals.data?.refusals), [refusals.data]);
  const bootError = chain.error || (!info && infoQuery.error)
    ? `Cannot reach an asset-payments chain at ${config.data?.nodeUrl}: ${errorMessage(chain.error ?? infoQuery.error)}`
    : null;

  const [wallets, setWallets] = useState<WalletDescriptor[]>([]);
  const rescanWallets = useCallback(() => setWallets(installedWallets()), []);
  const [walletSdkError, setWalletSdkError] = useState<string | null>(null);
  useEffect(() => {
    if (!config.data) return;
    window.addEventListener('yacidevkit:ready', rescanWallets);
    if (config.data.devkitWalletSdkUrl) {
      loadScript(config.data.devkitWalletSdkUrl).then(rescanWallets, (error) => setWalletSdkError(errorMessage(error)));
    }
    rescanWallets();
    const timers = [300, 1_000, 2_500].map((delay) => setTimeout(rescanWallets, delay));
    return () => {
      window.removeEventListener('yacidevkit:ready', rescanWallets);
      timers.forEach(clearTimeout);
    };
  }, [config.data, rescanWallets]);

  const [session, setSession] = useState<SigningRequest | null>(null);
  const [history, setHistory] = useState<SubmittedCommand[]>([]);
  useEffect(() => {
    if (api) setHistory(loadHistory(api.chainId));
  }, [api]);
  const remember = useCallback((command: SubmittedCommand) => {
    if (!api) return;
    setHistory((list) => {
      const next = [command, ...list.filter((entry) => entry.commandId !== command.commandId)];
      saveHistory(api.chainId, next);
      return next;
    });
  }, [api]);

  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 1_000);
    return () => clearInterval(timer);
  }, []);

  const value = useMemo<ConsoleValue>(() => ({ config: config.data, api, info, bootError, wallets, rescanWallets,
    walletSdkError, session, setSession, history, remember, now }), [config.data, api, info, bootError, wallets,
    rescanWallets, walletSdkError, session, history, remember, now]);
  return <ConsoleContext.Provider value={value}>{children}</ConsoleContext.Provider>;
}
