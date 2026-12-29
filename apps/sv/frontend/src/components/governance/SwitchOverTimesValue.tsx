// Copyright © Splice contributors

import { Box, Chip, Tooltip, Typography } from '@mui/material';
import {
  SWITCH_OVER_UNSET_LABEL,
  switchOverConfigValueToDisplayEntries,
} from '../forms/formValidators';
import { knownKeysOrNull, useSwitchOverKeys } from '../../hooks/useSwitchOverKeys';
import {
  findKnownSwitchOverKey,
  UNKNOWN_SWITCH_OVER_KEY_WARNING,
  type SwitchOverScope,
} from '../../utils/switchOverKeys';

interface SwitchOverTimesValueProps {
  value: string | null | undefined;
  scope: SwitchOverScope;
  'data-testid'?: string;
}

export const SwitchOverTimesValue: React.FC<SwitchOverTimesValueProps> = ({
  value,
  scope,
  'data-testid': testId,
}) => {
  const knownKeys = knownKeysOrNull(useSwitchOverKeys(scope));
  const entries = switchOverConfigValueToDisplayEntries(value);

  if (entries.length === 0) {
    return (
      <Typography variant="body2" data-testid={testId} sx={{ fontFamily: 'monospace' }}>
        {SWITCH_OVER_UNSET_LABEL}
      </Typography>
    );
  }

  return (
    <Box
      data-testid={testId}
      sx={{ display: 'flex', flexDirection: 'column', gap: 0.5, textAlign: 'left' }}
    >
      {entries.map(entry => {
        const known = findKnownSwitchOverKey(knownKeys, entry.key);
        return (
          <Box key={entry.key} sx={{ display: 'flex', alignItems: 'center', gap: 1 }}>
            <Tooltip title={known?.description ?? ''}>
              <Typography variant="body2" sx={{ fontFamily: 'monospace' }}>
                {entry.key} → {entry.time}
              </Typography>
            </Tooltip>
            {knownKeys && !known && (
              <Tooltip title={UNKNOWN_SWITCH_OVER_KEY_WARNING}>
                <Chip
                  size="small"
                  color="warning"
                  variant="outlined"
                  label="Unknown key"
                  data-testid={`switchover-unknown-key-${entry.key}`}
                />
              </Tooltip>
            )}
          </Box>
        );
      })}
    </Box>
  );
};
