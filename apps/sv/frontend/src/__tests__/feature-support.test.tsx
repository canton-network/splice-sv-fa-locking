// Copyright © Splice contributors

import { renderHook, waitFor } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { beforeAll, beforeEach, describe, expect, test } from 'vitest';
import { useFeatureSupport } from '../contexts/SvContext';
import { loginOnMount, testQueryClient, Wrapper } from './helpers';
import { server, svUrl } from './setup/setup';

beforeAll(() => loginOnMount('sv1'));

// TODO(canton-network/splice-sv-fa-locking#321): remove these flag cases, and
// this file if no other feature is left.
describe('useFeatureSupport', () => {
  // The query client is shared between tests: drop the data an earlier test
  // loaded, so that each test reads its own response.
  beforeEach(() => testQueryClient.removeQueries({ queryKey: ['featureSupport'] }));

  test('reads the revoke right instruction flag', async () => {
    const { result } = renderHook(() => useFeatureSupport(), { wrapper: Wrapper });

    await waitFor(() => {
      expect(result.current.data).toEqual({ revokeFeaturedAppRightInstruction: true });
    });
  });

  test('reads an unknown revoke right instruction flag', async () => {
    server.use(
      http.get(`${svUrl}/v0/admin/feature-support`, () =>
        HttpResponse.json({ revoke_featured_app_right_instruction: 'unknown' })
      )
    );

    const { result } = renderHook(() => useFeatureSupport(), { wrapper: Wrapper });

    await waitFor(() => {
      expect(result.current.data).toBeDefined();
      expect(result.current.data?.revokeFeaturedAppRightInstruction).toBeUndefined();
    });
  });

  test('reads an unsupported revoke right instruction flag as off', async () => {
    server.use(
      http.get(`${svUrl}/v0/admin/feature-support`, () =>
        HttpResponse.json({
          revoke_featured_app_right_instruction: 'unsupported',
        })
      )
    );

    const { result } = renderHook(() => useFeatureSupport(), { wrapper: Wrapper });

    await waitFor(() => {
      expect(result.current.data).toEqual({ revokeFeaturedAppRightInstruction: false });
    });
  });

  test('treats a flag missing from an older Scan as off', async () => {
    server.use(http.get(`${svUrl}/v0/admin/feature-support`, () => HttpResponse.json({})));

    const { result } = renderHook(() => useFeatureSupport(), { wrapper: Wrapper });

    await waitFor(() => {
      expect(result.current.data).toEqual({ revokeFeaturedAppRightInstruction: false });
    });
  });
});
