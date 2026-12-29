// Copyright © Splice contributors

import dayjs from 'dayjs';
import { dateTimeFormatISO } from '@canton-network/splice-common-frontend-utils';
import {
  Autocomplete,
  Box,
  Button,
  Checkbox,
  FormControlLabel,
  IconButton,
  Stack,
  TextField as MuiTextField,
  Tooltip,
  Typography,
} from '@mui/material';
import { DeleteOutlined, InfoOutlined } from '@mui/icons-material';
import { withForm } from '../../hooks/form';
import { useSwitchOverKeys, knownKeysOrNull } from '../../hooks/useSwitchOverKeys';
import {
  findKnownSwitchOverKey,
  minSwitchOverTime,
  UNKNOWN_SWITCH_OVER_KEY_WARNING,
  type SwitchOverScope,
} from '../../utils/switchOverKeys';
import {
  validateSwitchOverTimes,
  visibleSwitchOverRows,
  type SwitchOverEntry,
} from '../forms/formValidators';
import type { CommonProposalFormData, ConfigFormData } from '../../utils/types';
import {
  CREATE_PROPOSAL_FIELD_HELPER_SX,
  CREATE_PROPOSAL_FIELD_LABEL_SX,
} from '../../constants/createProposalLayout';

interface SwitchOverCapableFormData {
  common: CommonProposalFormData;
  config: ConfigFormData;
  switchOverTimes: { entries: SwitchOverEntry[]; allowNonFutureDated: boolean };
}

const SWITCH_OVER_RULES =
  'Each key must be unique and non-empty. Each new or changed switch-over time must be at or ' +
  'after the minimum for its key (1 day after the Effective Date for unknown keys), unless ' +
  "'Allow non-future-dated switch-over times' is enabled or the proposal takes effect at threshold.";

export const SwitchOverTimesField = withForm({
  defaultValues: {} as SwitchOverCapableFormData, // type carrier only
  props: {
    effectiveDate: undefined as string | undefined,
    title: '',
    currentEntries: [] as SwitchOverEntry[],
    readOnly: false,
    scope: 'dso_rules' as SwitchOverScope,
  },
  render: ({ form, effectiveDate, title, currentEntries, readOnly, scope }) => {
    const allowNonFutureDated = form.state.values.switchOverTimes.allowNonFutureDated;
    // withForm renders this function as a React component, so hooks are allowed here.
    // eslint-disable-next-line react-hooks/rules-of-hooks
    const keysState = useSwitchOverKeys(scope);
    const knownKeys = knownKeysOrNull(keysState);
    const effective = form.state.values.common.effectiveDate.effectiveDate;
    const isNewRow = (key: string) => !currentEntries.some(c => c.key.trim() === key.trim());
    const defaultNewTime = () => dayjs(effectiveDate).add(24, 'hour').format(dateTimeFormatISO);

    return (
      <Stack spacing={2}>
        <Box sx={{ display: 'flex', alignItems: 'center', gap: 0.5 }}>
          <Typography component="p">{title}</Typography>
          <Tooltip title={SWITCH_OVER_RULES}>
            <InfoOutlined
              fontSize="small"
              color="action"
              data-testid="switchover-rules-info"
              aria-label={SWITCH_OVER_RULES}
            />
          </Tooltip>
        </Box>
        {keysState.status === 'error' && !readOnly && (
          <Typography
            component="p"
            data-testid="switchover-keys-unavailable"
            sx={{ ...CREATE_PROPOSAL_FIELD_HELPER_SX, color: 'text.secondary' }}
          >
            Known switch-over keys are not available
          </Typography>
        )}

        <form.Field
          name="switchOverTimes.entries"
          mode="array"
          validators={{
            // Gate via onChange (self-clearing), not onSubmit (stays stale on nested
            // edits). Re-runs: onChangeListenTo for deps + per-row listeners for edits.
            onChange: () =>
              validateSwitchOverTimes(
                form.state.values.switchOverTimes.entries,
                form.state.values.switchOverTimes.allowNonFutureDated,
                form.state.values.common.effectiveDate.effectiveDate,
                currentEntries,
                knownKeys
              ),
            onChangeListenTo: ['common.effectiveDate', 'switchOverTimes.allowNonFutureDated'],
          }}
        >
          {arrayField => (
            <Stack spacing={1}>
              {visibleSwitchOverRows(arrayField.state.value).map(({ index: i }) => (
                <Box key={i} sx={{ display: 'flex', gap: 2, alignItems: 'flex-start' }}>
                  <form.AppField
                    name={`switchOverTimes.entries[${i}].key`}
                    listeners={{
                      // Re-validate the parent array field so the submit gate self-heals.
                      onChange: () => void form.validateField('switchOverTimes.entries', 'change'),
                    }}
                  >
                    {field => {
                      const value = field.state.value ?? '';
                      const used = new Set(
                        arrayField.state.value.filter((_, j) => j !== i).map(e => e.key.trim())
                      );
                      const options = (knownKeys ?? [])
                        .filter(k => !used.has(k.key))
                        .map(k => k.key);
                      const known = findKnownSwitchOverKey(knownKeys, value);
                      return (
                        <Box sx={{ flex: 1, minWidth: 320 }}>
                          <Typography
                            component="label"
                            htmlFor={`switchover-key-${i}`}
                            sx={{ ...CREATE_PROPOSAL_FIELD_LABEL_SX, display: 'block', mb: 1 }}
                          >
                            Key
                          </Typography>
                          <Autocomplete
                            freeSolo
                            id={`switchover-key-${i}`}
                            disabled={readOnly}
                            options={options}
                            loading={keysState.status === 'loading'}
                            inputValue={value}
                            onInputChange={(_, v) => field.handleChange(v)}
                            onChange={(_, picked) => {
                              if (typeof picked !== 'string') return;
                              const pickedInfo = findKnownSwitchOverKey(knownKeys, picked);
                              if (pickedInfo && isNewRow(picked)) {
                                form.setFieldValue(
                                  `switchOverTimes.entries[${i}].time`,
                                  dayjs(effective)
                                    .add(pickedInfo.defaultOffset)
                                    .format(dateTimeFormatISO)
                                );
                              }
                            }}
                            renderOption={(props, option) => {
                              const { key: liKey, ...rest } = props;
                              return (
                                <li key={liKey} {...rest}>
                                  <Box>
                                    <Typography variant="body2">{option}</Typography>
                                    <Typography variant="caption" color="text.secondary">
                                      {findKnownSwitchOverKey(knownKeys, option)?.description}
                                    </Typography>
                                  </Box>
                                </li>
                              );
                            }}
                            renderInput={params => (
                              <MuiTextField
                                {...params}
                                placeholder="e.g. amulet-v2"
                                slotProps={{
                                  ...params.slotProps,
                                  htmlInput: {
                                    ...params.slotProps.htmlInput,
                                    'data-testid': `switchover-key-${i}`,
                                  },
                                }}
                              />
                            )}
                          />
                          {known ? (
                            <Typography
                              component="div"
                              data-testid={`switchover-key-description-${i}`}
                              sx={CREATE_PROPOSAL_FIELD_HELPER_SX}
                            >
                              <div>{known.description}</div>
                              <div>{known.guidance}</div>
                            </Typography>
                          ) : knownKeys && value.trim() !== '' ? (
                            <Typography
                              component="p"
                              data-testid={`switchover-key-warning-${i}`}
                              sx={{ ...CREATE_PROPOSAL_FIELD_HELPER_SX, color: 'warning.main' }}
                            >
                              {UNKNOWN_SWITCH_OVER_KEY_WARNING}
                            </Typography>
                          ) : null}
                        </Box>
                      );
                    }}
                  </form.AppField>

                  <form.AppField
                    name={`switchOverTimes.entries[${i}].time`}
                    listeners={{
                      onChange: () => void form.validateField('switchOverTimes.entries', 'change'),
                    }}
                  >
                    {field => (
                      <field.DateField
                        id={`switchover-time-${i}`}
                        title="Switch-over time"
                        minDate={minSwitchOverTime(
                          arrayField.state.value[i]?.key ?? '',
                          effective,
                          allowNonFutureDated,
                          knownKeys
                        )}
                        disabled={readOnly}
                      />
                    )}
                  </form.AppField>

                  <IconButton
                    aria-label="remove switch-over"
                    data-testid={`switchover-remove-${i}`}
                    disabled={readOnly}
                    // Centre on the 56px inputs below the 22px + 8px field labels.
                    sx={{ mt: '38px' }}
                    onClick={() => arrayField.removeValue(i)}
                  >
                    <DeleteOutlined />
                  </IconButton>
                </Box>
              ))}

              <Button
                variant="outlined"
                data-testid="switchover-add"
                disabled={readOnly}
                onClick={() => arrayField.pushValue({ key: '', time: defaultNewTime() })}
              >
                Add switch-over
              </Button>
            </Stack>
          )}
        </form.Field>

        <form.Subscribe
          selector={state =>
            validateSwitchOverTimes(
              state.values.switchOverTimes.entries,
              state.values.switchOverTimes.allowNonFutureDated,
              state.values.common.effectiveDate.effectiveDate,
              currentEntries,
              knownKeys
            )
          }
        >
          {error =>
            error ? (
              <Typography
                component="p"
                data-testid="switchover-error"
                sx={{ ...CREATE_PROPOSAL_FIELD_HELPER_SX, color: 'error.main' }}
              >
                {error}
              </Typography>
            ) : null
          }
        </form.Subscribe>

        <form.AppField name="switchOverTimes.allowNonFutureDated">
          {field => (
            <FormControlLabel
              control={
                <Checkbox
                  checked={!!field.state.value}
                  onChange={e => field.handleChange(e.target.checked)}
                  data-testid="switchover-allow-non-future"
                  disabled={readOnly}
                />
              }
              label="Allow non-future-dated switch-over times"
            />
          )}
        </form.AppField>
      </Stack>
    );
  },
});
