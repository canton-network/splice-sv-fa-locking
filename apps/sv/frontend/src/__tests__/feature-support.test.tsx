// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { renderHook, waitFor } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { beforeAll, describe, expect, test } from 'vitest';
import { useFeatureSupport } from '../contexts/SvContext';
import { loginOnMount, Wrapper } from './helpers';
import { server, svUrl } from './setup/setup';

beforeAll(() => loginOnMount('sv1'));

describe('useFeatureSupport', () => {
  test('reads the revoke right instruction flag', async () => {
    const { result } = renderHook(() => useFeatureSupport(), { wrapper: Wrapper });

    await waitFor(() => {
      expect(result.current.data).toEqual({ revokeFeaturedAppRightInstruction: true });
    });
  });

  test('treats a missing revoke right instruction flag as off', async () => {
    server.use(http.get(`${svUrl}/v0/admin/feature-support`, () => HttpResponse.json({})));

    const { result } = renderHook(() => useFeatureSupport(), { wrapper: Wrapper });

    await waitFor(() => {
      expect(result.current.data).toEqual({ revokeFeaturedAppRightInstruction: false });
    });
  });
});
