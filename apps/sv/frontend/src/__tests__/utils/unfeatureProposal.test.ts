// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { describe, expect, test } from 'vitest';
import type { ActionRequiringConfirmation } from '@daml.js/splice-dso-governance/lib/Splice/DsoRules';
import { actionTagToTitle, buildProposal } from '../../utils/governance';

const provider = 'a-party-id::1014912492';

const revokeByInstructionAction = {
  tag: 'ARC_DsoRules',
  value: {
    dsoAction: {
      tag: 'SRARC_CreateRevokeFeaturedAppRightInstruction',
      value: { provider },
    },
  },
} as ActionRequiringConfirmation;

describe('Unfeature votes that name the provider', () => {
  test('are titled like the contract-id unfeature votes', () => {
    const titles = actionTagToTitle('Amulet');
    expect(titles.SRARC_CreateRevokeFeaturedAppRightInstruction).toBe('Unfeature Application');
    expect(titles.SRARC_RevokeFeaturedAppRight).toBe('Unfeature Application');
  });

  test('build a proposal holding the provider', () => {
    expect(buildProposal(revokeByInstructionAction)).toEqual({ provider });
  });
});
