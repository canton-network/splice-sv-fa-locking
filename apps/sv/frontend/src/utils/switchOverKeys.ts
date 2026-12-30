// Copyright © Splice contributors

import dayjs, { Dayjs } from 'dayjs';
import duration, { Duration } from 'dayjs/plugin/duration';
import type {
  ListSwitchOverKeysResponse,
  SwitchOverKeyInfoScopeEnum,
} from '@canton-network/sv-openapi';

dayjs.extend(duration);

export type SwitchOverScope = SwitchOverKeyInfoScopeEnum;

export type KnownSwitchOverKey = {
  key: string;
  scope: SwitchOverScope;
  description: string;
  guidance: string;
  defaultOffset: Duration;
  minOffset: Duration | null;
};

export const UNKNOWN_SWITCH_OVER_KEY_WARNING =
  'Unknown switch-over key. No code reads this key, so it has no effect.';

// Minimum for unknown keys, and for all keys when the key list is unavailable.
export const DEFAULT_SWITCH_OVER_MIN_OFFSET: Duration = dayjs.duration('PT24H');

export const parseSwitchOverKeys = (response: ListSwitchOverKeysResponse): KnownSwitchOverKey[] =>
  response.keys.map(k => ({
    key: k.key,
    scope: k.scope,
    description: k.description,
    guidance: k.guidance,
    defaultOffset: dayjs.duration(k.default_offset),
    minOffset: k.min_offset ? dayjs.duration(k.min_offset) : null,
  }));

export const findKnownSwitchOverKey = (
  knownKeys: KnownSwitchOverKey[] | null,
  key: string
): KnownSwitchOverKey | undefined => knownKeys?.find(k => k.key === key.trim());

// Earliest accepted time for `key`, or null for no minimum. `knownKeys` holds the keys of
// one scope; null means the key list is unavailable.
export const minSwitchOverTime = (
  key: string,
  effectiveDate: string | undefined,
  allowNonFutureDated: boolean,
  knownKeys: KnownSwitchOverKey[] | null
): Dayjs | null => {
  if (allowNonFutureDated || !effectiveDate) return null;
  const known = findKnownSwitchOverKey(knownKeys, key);
  if (known) {
    return known.minOffset ? dayjs(effectiveDate).add(known.minOffset) : null;
  }
  return dayjs(effectiveDate).add(DEFAULT_SWITCH_OVER_MIN_OFFSET);
};

export const minOffsetFor = (
  key: string,
  knownKeys: KnownSwitchOverKey[] | null
): Duration | null => {
  const known = findKnownSwitchOverKey(knownKeys, key);
  return known ? known.minOffset : DEFAULT_SWITCH_OVER_MIN_OFFSET;
};

export const formatOffset = (d: Duration): string => {
  // Work from the total, because dayjs does not normalize parsed ISO strings (PT24H has hours() === 24).
  const totalMinutes = Math.floor(d.asMinutes());
  const parts: [number, string][] = [
    [Math.floor(totalMinutes / 1440), 'day'],
    [Math.floor((totalMinutes % 1440) / 60), 'hour'],
    [totalMinutes % 60, 'minute'],
  ];
  const text = parts
    .filter(([n]) => n > 0)
    .map(([n, unit]) => `${n} ${unit}${n === 1 ? '' : 's'}`)
    .join(' ');
  return text === '' ? '0 minutes' : text;
};
