// Copyright © Splice contributors
import { UserContext, DsoInfo, SvInfo } from '@canton-network/splice-common-frontend';
import { Contract } from '@canton-network/splice-common-frontend-utils';
import { useQuery, UseQueryResult } from '@tanstack/react-query';
import { useContext } from 'react';

import { AmuletRules } from '@daml.js/splice-amulet/lib/Splice/AmuletRules';
import { SvNodeState } from '@daml.js/splice-dso-governance/lib/Splice/DSO/SvState';
import { DsoRules } from '@daml.js/splice-dso-governance/lib/Splice/DsoRules';

import { useDappModeConfig } from '../utils';
import { useGovernanceReadClient } from './GovernanceReadClientContext';

// Whether a query of the governance read client may run. In dApp mode it
// reads Scan, which needs no authentication. Otherwise it reads the SV app,
// which serves only a logged-in user, so the query needs to wait for the token.
//
// dApp mode mounts no UserProvider, so the user context is absent there.
const useGovernanceReadEnabled = (): boolean => {
  const dappMode = useDappModeConfig();
  const userAccessToken = useContext(UserContext)?.userAccessToken;
  return dappMode !== undefined || !!userAccessToken;
};

export const useDsoInfos = (): UseQueryResult<DsoInfo & Partial<SvInfo>> => {
  const { getDsoInfo } = useGovernanceReadClient();
  return useQuery({
    enabled: useGovernanceReadEnabled(),
    queryKey: ['getDsoInfo', DsoRules, AmuletRules],
    queryFn: async () => {
      const resp = await getDsoInfo();
      return {
        svUser: resp.sv_user,
        svPartyId: resp.sv_party_id,
        dsoPartyId: resp.dso_party_id,
        votingThreshold: BigInt(resp.voting_threshold),
        amuletRules: Contract.decodeOpenAPI(resp.amulet_rules.contract, AmuletRules),
        dsoRules: Contract.decodeOpenAPI(resp.dso_rules.contract, DsoRules),
        nodeStates: resp.sv_node_states.map(c => Contract.decodeOpenAPI(c.contract, SvNodeState)),
      };
    },
  });
};

// TODO(canton-network/splice-sv-fa-locking#321): remove revokeInstructionFlag
// and revokeFeaturedAppRightInstruction in useFeatureSupport.
const revokeInstructionFlag = (flag: string | undefined): boolean | undefined => {
  switch (flag) {
    case 'supported':
      return true;
    case 'unknown':
      return undefined;
    default:
      // 'unsupported', or left out by a Scan of an earlier release.
      return false;
  }
};

export const useFeatureSupport = (): UseQueryResult<{
  // Undefined when the backend could not determine it.
  revokeFeaturedAppRightInstruction: boolean | undefined;
}> => {
  const { featureSupport } = useGovernanceReadClient();
  return useQuery({
    enabled: useGovernanceReadEnabled(),
    queryKey: ['featureSupport'],
    queryFn: async () => {
      const resp = await featureSupport();
      return {
        revokeFeaturedAppRightInstruction: revokeInstructionFlag(
          resp.revoke_featured_app_right_instruction
        ),
      };
    },
  });
};
