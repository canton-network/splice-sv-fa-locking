// Copyright © Splice contributors

import { useQuery } from '@tanstack/react-query';
import { useOptionalSvAdminClient } from '../contexts/SvAdminServiceContext';
import {
  parseSwitchOverKeys,
  type KnownSwitchOverKey,
  type SwitchOverScope,
} from '../utils/switchOverKeys';

export type SwitchOverKeysState =
  | { status: 'ready'; keys: KnownSwitchOverKey[] }
  | { status: 'loading' }
  | { status: 'error' }
  | { status: 'unavailable' };

// The known keys of one scope. 'unavailable' in dApp mode (no SV admin API).
export const useSwitchOverKeys = (scope: SwitchOverScope): SwitchOverKeysState => {
  const client = useOptionalSvAdminClient();
  // The client is a stable per-session context value and not serializable, so it is not part of the key.
  // eslint-disable-next-line @tanstack/query/exhaustive-deps
  const query = useQuery({
    queryKey: ['listSwitchOverKeys'],
    queryFn: async () => (client ? parseSwitchOverKeys(await client.listSwitchOverKeys()) : []),
    enabled: client !== undefined,
    staleTime: Infinity,
  });
  if (!client) return { status: 'unavailable' };
  if (query.isPending) return { status: 'loading' };
  if (query.isError) return { status: 'error' };
  return { status: 'ready', keys: query.data.filter(k => k.scope === scope) };
};

export const knownKeysOrNull = (state: SwitchOverKeysState): KnownSwitchOverKey[] | null =>
  state.status === 'ready' ? state.keys : null;
