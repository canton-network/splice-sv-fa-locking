// Copyright © Splice contributors

import { ActionRequiringConfirmation } from '@daml.js/splice-dso-governance/lib/Splice/DsoRules';
import { Alert, Box, Button } from '@mui/material';
import { useSearchParams } from 'react-router';
import { Loading } from '@canton-network/splice-common-frontend';
import { useDsoInfos, useFeatureSupport } from '../../contexts/SvContext';
import dayjs from 'dayjs';
import {
  activityWeightToOptional,
  appKindSelectOptions,
  appKindToOptional,
  createProposalActions,
  getInitialExpiration,
  opsPartiesToOptional,
} from '../../utils/governance';
import { dateTimeFormatISO } from '@canton-network/splice-common-frontend-utils';
import { useAppForm } from '../../hooks/form';
import { useStore } from '@tanstack/react-form';
import {
  CREATE_PROPOSAL_LABEL_EFFECTIVE_AT,
  CREATE_PROPOSAL_LABEL_FEATURED_APP_CONTRACT_ID,
  CREATE_PROPOSAL_LABEL_PROPOSAL_SUMMARY,
  CREATE_PROPOSAL_LABEL_PROPOSAL_TYPE,
  CREATE_PROPOSAL_LABEL_PROVIDER_PARTY_ID,
  CREATE_PROPOSAL_LABEL_SUPPORTING_URL,
  CREATE_PROPOSAL_LABEL_THRESHOLD_DEADLINE,
  SUPPORTING_URL_PLACEHOLDER,
  THRESHOLD_DEADLINE_SUBTITLE,
} from '../../utils/constants';
import { CommonProposalFormData } from '../../utils/types';
import { ContractId } from '@daml/types';
import { FeaturedAppRight } from '@daml.js/splice-amulet/lib/Splice/Amulet';
import {
  validateActivityWeight,
  validateEffectiveDate,
  validateExpiration,
  validateExpiryEffectiveDate,
  validateOpsParties,
  validatePartyId,
  validateSummary,
  validateUrl,
} from './formValidators';
import { FormLayout } from './FormLayout';
import { EffectiveDateField } from '../form-components/EffectiveDateField';
import { OpsPartiesField } from '../form-components/OpsPartiesField';
import { useEffect, useState } from 'react';
import { ProposalSummary } from '../governance/ProposalSummary';
import { ProposalSubmissionError } from '../form-components/ProposalSubmissionError';
import { useProposalMutation } from '../../hooks/useProposalMutation';
import { useGovernanceReadClient } from '../../contexts/GovernanceReadClientContext';
import { useFeaturedAppRightPicker } from '../../hooks/useFeaturedAppRightPicker';
import { GrantWarnings } from './GrantWarnings';
import { createProposalSubmitButtonSx } from '../../constants/formButtonStyles';

type ProviderId = string;
// TODO(canton-network/splice-sv-fa-locking#321): remove FeaturedAppRightId
// and the rightCid field, also from defaultValues.
type FeaturedAppRightId = string;

interface ExtraFormField {
  idValue: ProviderId;
  partyId: ProviderId;
  rightCid: FeaturedAppRightId;
  activityWeight: string;
  appKind: string;
  opsParties: string[];
}

export type GrantRevokeFeaturedAppFormData = CommonProposalFormData & ExtraFormField;

const GRANT_REVOKE_FEATURED_APP_CONFIG = {
  SRARC_GrantFeaturedAppRight: {
    providerFieldTitle: CREATE_PROPOSAL_LABEL_PROVIDER_PARTY_ID,
    testIdPrefix: 'grant-featured-app',
    reviewFormKey: 'grant-right' as const,
  },
  SRARC_RevokeFeaturedAppRight: {
    providerFieldTitle: CREATE_PROPOSAL_LABEL_PROVIDER_PARTY_ID,
    testIdPrefix: 'revoke-featured-app',
    reviewFormKey: 'revoke-right' as const,
  },
} as const;

export type GrantRevokeFeaturedAppActions = keyof typeof GRANT_REVOKE_FEATURED_APP_CONFIG;

export interface GrantRevokeFeaturedAppFormProps {
  selectedAction: GrantRevokeFeaturedAppActions;
}

// TODO(canton-network/splice-sv-fa-locking#321): remove RevokeFormType and
// useFormType: the form always creates an InstructionVote.
//
// Which vote the form to unfeature an app creates. A DirectVote names the
// provider's FeaturedAppRight by contract id. Once the underlock automation is
// in place, it can replace a provider's FeaturedAppRight with a new contract,
// so such a vote can go stale before it executes. An InstructionVote names
// only the provider and creates a RevokeFeaturedAppRightInstruction. The
// trigger that executes it archives whichever FeaturedAppRight the provider
// has at that time.
type RevokeFormType = 'Loading' | 'DirectVote' | 'InstructionVote';

// The RevokeFormType that the revoke right instruction flag selects. It is
// 'Loading' until the flag is first known, and follows the flag when a later
// poll changes it. While the flag is unknown, because the feature support
// fails to load or the backend could not determine the flag, it stays as it
// was.
const useFormType = (): RevokeFormType => {
  const flag = useFeatureSupport().data?.revokeFeaturedAppRightInstruction;
  const [formType, setFormType] = useState<RevokeFormType>('Loading');
  const nextFormType: RevokeFormType =
    flag === undefined ? formType : flag ? 'InstructionVote' : 'DirectVote';
  if (nextFormType !== formType) {
    setFormType(nextFormType);
  }
  return nextFormType;
};

export const GrantRevokeFeaturedAppForm: React.FC<GrantRevokeFeaturedAppFormProps> = props => {
  const { selectedAction } = props;
  const readClient = useGovernanceReadClient();
  const dsoInfosQuery = useDsoInfos();
  const initialExpiration = getInitialExpiration(dsoInfosQuery.data);
  const initialEffectiveDate = dayjs(initialExpiration).add(1, 'day');
  const [showConfirmation, setShowConfirmation] = useState(false);
  // TODO(canton-network/splice-sv-fa-locking#321): remove the picker: only
  // the DirectVote form uses it.
  const picker = useFeaturedAppRightPicker(readClient);
  const mutation = useProposalMutation();

  // TODO(#1819): use either search params or props and not both.
  const formAction: GrantRevokeFeaturedAppActions =
    (useSearchParams()[0]?.get('action') as GrantRevokeFeaturedAppActions) || selectedAction;

  const { providerFieldTitle, testIdPrefix, reviewFormKey } =
    GRANT_REVOKE_FEATURED_APP_CONFIG[formAction];
  const createProposalAction = createProposalActions.find(a => a.value === formAction);
  // TODO(canton-network/splice-sv-fa-locking#321): remove formType,
  // revokeFormType and the tracking of form type changes below.
  //
  // The hook runs for both actions, as hooks must; the grant form has no
  // RevokeFormType.
  const formType = useFormType();
  const revokeFormType = formAction === 'SRARC_RevokeFeaturedAppRight' ? formType : undefined;

  // Data the user entered on the revoke featured app right form is no
  // longer valid when the `revokeFeaturedAppRightInstruction` feature flag
  // switches the revoke form between DirectVote and InstructionVote.
  // The form asks the user to acknowledge the form type change and start over.
  //
  // The first type after 'Loading' needs no confirmation. A vote request already
  // sent finishes first: on success the form is left, and only on failure
  // does the confirmation show.
  const [previousFormType, setPreviousFormType] = useState(revokeFormType);
  const [formTypeChanged, setFormTypeChanged] = useState(false);
  if (revokeFormType !== previousFormType) {
    setPreviousFormType(revokeFormType);
    setFormTypeChanged(
      previousFormType !== undefined &&
        previousFormType !== 'Loading' &&
        revokeFormType !== undefined &&
        revokeFormType !== 'Loading'
    );
  }

  const validateRevokeProviderHasRight = async (value: string) => {
    if (validatePartyId(value)) return undefined;

    try {
      const response = await readClient.listFeaturedAppRightsByProvider(value);
      return response.featured_app_rights.length === 0
        ? 'This provider has no featured application right'
        : undefined;
    } catch {
      return 'Could not load featured application rights for this provider';
    }
  };

  const validateGrantProviderExists = async (value: string) => {
    if (formAction !== 'SRARC_GrantFeaturedAppRight') return undefined;
    if (validatePartyId(value)) return undefined;

    try {
      await readClient.checkPartyIsHosted(value);
      return undefined;
    } catch {
      return 'Provider party not found on ledger';
    }
  };

  const defaultValues: GrantRevokeFeaturedAppFormData = {
    action: createProposalAction?.name || '',
    expiryDate: initialExpiration.format(dateTimeFormatISO),
    effectiveDate: {
      type: 'custom',
      effectiveDate: initialEffectiveDate.format(dateTimeFormatISO),
    },
    url: '',
    summary: '',
    idValue: '',
    partyId: '',
    rightCid: '',
    activityWeight: '',
    appKind: '',
    opsParties: [],
  };

  const form = useAppForm({
    defaultValues,

    onSubmit: async ({ value }) => {
      const actionMap: Record<
        GrantRevokeFeaturedAppActions,
        (formValues: GrantRevokeFeaturedAppFormData) => ActionRequiringConfirmation
      > = {
        SRARC_GrantFeaturedAppRight: formValues => ({
          tag: 'ARC_DsoRules',
          value: {
            dsoAction: {
              tag: 'SRARC_GrantFeaturedAppRight',
              value: {
                provider: formValues.idValue,
                activityWeight: activityWeightToOptional(formValues.activityWeight),
                appKind: appKindToOptional(formValues.appKind),
                opsParties: opsPartiesToOptional(formValues.opsParties),
              },
            },
          },
        }),
        // TODO(canton-network/splice-sv-fa-locking#321): always create
        // SRARC_CreateRevokeFeaturedAppRightInstruction; remove the
        // SRARC_RevokeFeaturedAppRight branch.
        SRARC_RevokeFeaturedAppRight: formValues =>
          revokeFormType === 'InstructionVote'
            ? {
                tag: 'ARC_DsoRules',
                value: {
                  dsoAction: {
                    tag: 'SRARC_CreateRevokeFeaturedAppRightInstruction',
                    value: { provider: formValues.partyId },
                  },
                },
              }
            : {
                tag: 'ARC_DsoRules',
                value: {
                  dsoAction: {
                    tag: 'SRARC_RevokeFeaturedAppRight',
                    value: { rightCid: formValues.rightCid as ContractId<FeaturedAppRight> },
                  },
                },
              },
      };

      const action = actionMap[formAction](value);

      if (!showConfirmation) {
        setShowConfirmation(true);
      } else {
        await mutation.mutateAsync({ formData: value, action }).catch(e => {
          console.error(`Failed to submit proposal`, e);
        });
      }
    },

    validators: {
      onChange: ({ value }) => {
        return validateExpiryEffectiveDate({
          expiration: value.expiryDate,
          effectiveDate: value.effectiveDate.effectiveDate,
        });
      },
    },
  });

  // TODO(canton-network/splice-sv-fa-locking#321): remove everything from
  // here to renderRevokeForm: the DirectVote contract id selection and the
  // notice that the vote type changed.
  useEffect(() => {
    if (revokeFormType !== 'DirectVote') return;

    const currentRightCid = form.state.values.rightCid;
    const hasSelectedOption = picker.rightOptions.some(option => option.value === currentRightCid);
    if (hasSelectedOption) return;

    const nextRightCid = picker.rightOptions.length === 1 ? picker.rightOptions[0].value : '';
    form.setFieldValue('rightCid', nextRightCid);
  }, [form, revokeFormType, picker.rightOptions]);

  const partyId = useStore(form.store, state => state.values.partyId);
  const providerHasNoRights =
    picker.providerSearched && picker.rightOptions.length === 0 && !validatePartyId(partyId);

  if (formTypeChanged && !mutation.isPending) {
    const restartForm = () => {
      form.reset();
      picker.resetOptions();
      mutation.reset();
      setShowConfirmation(false);
      setFormTypeChanged(false);
    };
    return (
      <FormLayout form={form} id={`${testIdPrefix}-form`} actionName={form.state.values.action}>
        <Alert severity="info" variant="outlined" data-testid={`${testIdPrefix}-type-changed`}>
          {revokeFormType === 'InstructionVote'
            ? 'Unfeature votes can now name just the provider, instead of a ' +
              'featured application contract ID.'
            : 'Unfeature votes must name a featured application contract ID ' +
              'again, instead of just the provider.'}{' '}
          The form has changed, so please fill it in again.
        </Alert>
        <Box sx={{ display: 'flex', justifyContent: 'center', pt: 2 }}>
          <Button
            disableElevation
            type="button"
            data-testid={`${testIdPrefix}-type-changed-ok`}
            onClick={restartForm}
            sx={createProposalSubmitButtonSx}
          >
            Back to the form
          </Button>
        </Box>
      </FormLayout>
    );
  }

  // TODO(canton-network/splice-sv-fa-locking#321): remove the 'Loading' and
  // 'DirectVote' cases; render only the InstructionVote provider field.
  const renderRevokeForm = (formType: RevokeFormType | undefined) => {
    switch (formType) {
      case undefined:
        return null;
      case 'Loading':
        return <Loading />;
      case 'DirectVote':
        return (
          <>
            <form.AppField
              name="partyId"
              validators={{
                onChange: ({ value }) => validatePartyId(value),
                onChangeAsyncDebounceMs: 500,
                onChangeAsync: ({ value }) => picker.loadFeaturedAppRightsAndValidate(value),
              }}
            >
              {field => (
                <field.TextField
                  title={providerFieldTitle}
                  id={`${testIdPrefix}-partyId`}
                  scrollableIdentifier
                  subtitle={
                    field.state.meta.isValidating
                      ? 'Loading Featured Application Contract IDs...'
                      : undefined
                  }
                  onChange={() => {
                    picker.resetOptions();
                  }}
                />
              )}
            </form.AppField>

            <form.AppField
              name="rightCid"
              validators={{
                onBlur: ({ value }) => picker.validateRightSelection(value),
                onChange: ({ value }) => picker.validateRightSelection(value),
              }}
            >
              {field => (
                <field.SelectField
                  title={CREATE_PROPOSAL_LABEL_FEATURED_APP_CONTRACT_ID}
                  id={`${testIdPrefix}-rightCid`}
                  options={picker.rightOptions}
                  scrollableIdentifier
                  disabled={picker.rightOptions.length === 0}
                  // A placeholder also hides the "Required" error while the
                  // field is empty, as it is in a fresh form.
                  placeholder={
                    providerHasNoRights
                      ? 'No Featured Application Contract IDs found for this provider'
                      : 'Select a featured application contract id'
                  }
                />
              )}
            </form.AppField>
          </>
        );
      case 'InstructionVote':
        return (
          <form.AppField
            name="partyId"
            validators={{
              onChange: ({ value }) => validatePartyId(value),
              onChangeAsyncDebounceMs: 500,
              onChangeAsync: ({ value }) => validateRevokeProviderHasRight(value),
            }}
          >
            {field => (
              <field.TextField
                title={providerFieldTitle}
                id={`${testIdPrefix}-partyId`}
                scrollableIdentifier
                subtitle={
                  field.state.meta.isValidating
                    ? 'Checking featured application rights...'
                    : undefined
                }
              />
            )}
          </form.AppField>
        );
    }
  };

  return (
    <>
      <FormLayout
        form={form}
        id={`${testIdPrefix}-form`}
        actionName={form.state.values.action}
        isReviewStep={showConfirmation}
      >
        {showConfirmation ? (
          <ProposalSummary
            actionName={form.state.values.action}
            url={form.state.values.url}
            summary={form.state.values.summary}
            expiryDate={form.state.values.expiryDate}
            effectiveDate={form.state.values.effectiveDate.effectiveDate}
            formType={reviewFormKey}
            grantRight={form.state.values.idValue}
            activityWeight={form.state.values.activityWeight}
            appKind={form.state.values.appKind}
            opsParties={form.state.values.opsParties}
            providerPartyId={form.state.values.partyId}
            // TODO(canton-network/splice-sv-fa-locking#321): remove
            // revokeRight.
            revokeRight={
              revokeFormType === 'InstructionVote' ? undefined : form.state.values.rightCid
            }
            onEdit={() => setShowConfirmation(false)}
            onSubmit={() => {}}
          />
        ) : (
          <>
            <form.AppField name="action">
              {field => (
                <field.ProposalTypeField
                  id={`${testIdPrefix}-action`}
                  title={CREATE_PROPOSAL_LABEL_PROPOSAL_TYPE}
                />
              )}
            </form.AppField>

            {formAction === 'SRARC_GrantFeaturedAppRight' && (
              <form.AppField
                name="idValue"
                validators={{
                  onBlur: ({ value }) => validatePartyId(value),
                  onChange: ({ value }) => validatePartyId(value),
                  onChangeAsyncDebounceMs: 500,
                  onChangeAsync: ({ value }) => validateGrantProviderExists(value),
                  onBlurAsync: ({ value }) => validateGrantProviderExists(value),
                }}
              >
                {field => (
                  <field.TextField
                    title={providerFieldTitle}
                    id={`${testIdPrefix}-idValue`}
                    scrollableIdentifier
                    subtitle={field.state.meta.isValidating ? 'Validating provider...' : undefined}
                  />
                )}
              </form.AppField>
            )}

            {formAction === 'SRARC_GrantFeaturedAppRight' && (
              <form.AppField
                name="activityWeight"
                validators={{
                  onBlur: ({ value }) => validateActivityWeight(value),
                  onChange: ({ value }) => validateActivityWeight(value),
                }}
              >
                {field => (
                  <field.TextField
                    title="App Composition Weight"
                    id={`${testIdPrefix}-activityWeight`}
                    subtitle="Optional. Leave blank to use the default weight"
                  />
                )}
              </form.AppField>
            )}

            {formAction === 'SRARC_GrantFeaturedAppRight' && (
              <form.AppField name="appKind">
                {field => (
                  <field.SelectField
                    title="App Category"
                    id={`${testIdPrefix}-appKind`}
                    options={appKindSelectOptions()}
                  />
                )}
              </form.AppField>
            )}

            {formAction === 'SRARC_GrantFeaturedAppRight' && (
              <form.Field
                name="opsParties"
                validators={{
                  // No onChangeListenTo on idValue: idValue has an async validator, and
                  // re-validating opsParties on every idValue change prevents canSubmit from
                  // settling. provider-not-in-opsParties is still enforced on submit.
                  onChange: ({ value }) => validateOpsParties(value, form.state.values.idValue),
                }}
              >
                {field => (
                  <OpsPartiesField
                    id={`${testIdPrefix}-opsParties`}
                    title="App Operations Parties"
                    subtitle="Optional. Parties whose submissions count as this app's activity."
                    value={field.state.value}
                    onChange={field.handleChange}
                    onBlur={field.handleBlur}
                    error={field.state.meta.errors?.[0]}
                  />
                )}
              </form.Field>
            )}

            {formAction === 'SRARC_GrantFeaturedAppRight' && (
              <form.Subscribe
                selector={state => ({
                  provider: state.values.idValue,
                  opsParties: state.values.opsParties,
                })}
                children={({ provider, opsParties }) => (
                  <GrantWarnings provider={provider} opsParties={opsParties} />
                )}
              />
            )}

            {renderRevokeForm(revokeFormType)}

            <form.AppField
              name="expiryDate"
              validators={{
                onChange: ({ value }) => validateExpiration(value),
                onBlur: ({ value }) => validateExpiration(value),
              }}
            >
              {field => (
                <field.DateField
                  title={CREATE_PROPOSAL_LABEL_THRESHOLD_DEADLINE}
                  description={THRESHOLD_DEADLINE_SUBTITLE}
                  id={`${testIdPrefix}-expiry-date`}
                />
              )}
            </form.AppField>

            <form.AppField
              name="effectiveDate"
              validators={{
                onChange: ({ value }) => validateEffectiveDate(value),
                onBlur: ({ value }) => validateEffectiveDate(value),
              }}
              children={_ => (
                <EffectiveDateField
                  title={CREATE_PROPOSAL_LABEL_EFFECTIVE_AT}
                  initialEffectiveDate={initialEffectiveDate.format(dateTimeFormatISO)}
                  id={`${testIdPrefix}-effective-date`}
                />
              )}
            />

            <form.AppField
              name="summary"
              validators={{
                onBlur: ({ value }) => validateSummary(value),
                onChange: ({ value }) => validateSummary(value),
              }}
            >
              {field => (
                <field.ProposalSummaryField
                  id={`${testIdPrefix}-summary`}
                  title={CREATE_PROPOSAL_LABEL_PROPOSAL_SUMMARY}
                />
              )}
            </form.AppField>

            <form.AppField
              name="url"
              validators={{
                onBlur: ({ value }) => validateUrl(value),
                onChange: ({ value }) => validateUrl(value),
              }}
            >
              {field => (
                <field.TextField
                  title={CREATE_PROPOSAL_LABEL_SUPPORTING_URL}
                  id={`${testIdPrefix}-url`}
                  muiTextFieldProps={{ placeholder: SUPPORTING_URL_PLACEHOLDER }}
                />
              )}
            </form.AppField>
          </>
        )}

        <form.AppForm>
          <ProposalSubmissionError error={mutation.error} />
          <form.FormErrors />
          <form.FormControls
            showConfirmation={showConfirmation}
            onEdit={() => setShowConfirmation(false)}
            // TODO(canton-network/splice-sv-fa-locking#321): remove disabled:
            // the form no longer waits for the form type.
            disabled={revokeFormType === 'Loading'}
          />
        </form.AppForm>
      </FormLayout>
    </>
  );
};
