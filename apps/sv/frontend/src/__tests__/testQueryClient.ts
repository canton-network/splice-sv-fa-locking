// Copyright © Splice contributors

import { replaceEqualDeep } from '@canton-network/splice-common-frontend-utils';
import { QueryClient } from '@tanstack/react-query';

export const testQueryClient = new QueryClient({
  defaultOptions: {
    queries: {
      refetchInterval: 500,
      structuralSharing: replaceEqualDeep,
      retry: false,
      gcTime: 0,
    },
  },
});
