// Copyright © Splice contributors

import dayjs from 'dayjs';
import duration from 'dayjs/plugin/duration';
import { describe, expect, test } from 'vitest';
import {
  formatOffset,
  minSwitchOverTime,
  parseSwitchOverKeys,
  type KnownSwitchOverKey,
} from '../../utils/switchOverKeys';

dayjs.extend(duration);

const effective = '2027-01-01T00:00';
const key = (k: string, minOffset: string | null): KnownSwitchOverKey => ({
  key: k,
  scope: 'dso_rules',
  description: '',
  guidance: '',
  defaultOffset: dayjs.duration('PT1H'),
  minOffset: minOffset ? dayjs.duration(minOffset) : null,
});
const known = [key('hour-min', 'PT1H'), key('no-min', null)];

describe('parseSwitchOverKeys', () => {
  test('parses offsets and scope', () => {
    const [parsed] = parseSwitchOverKeys({
      keys: [
        { key: 'k', scope: 'dso_rules', description: 'd', guidance: 'g', default_offset: 'PT24H' },
      ],
    });
    expect(parsed.scope).toBe('dso_rules');
    expect(parsed.defaultOffset.asDays()).toBe(1);
    expect(parsed.minOffset).toBeNull();
  });
});

describe('minSwitchOverTime', () => {
  test('uses the per-key minimum', () => {
    expect(minSwitchOverTime('hour-min', effective, false, known)?.toISOString()).toBe(
      dayjs(effective).add(1, 'hour').toISOString()
    );
  });
  test('has no minimum for a key without minOffset', () => {
    expect(minSwitchOverTime('no-min', effective, false, known)).toBeNull();
  });
  test('uses 1 day for unknown keys and for unavailable key lists', () => {
    const oneDay = dayjs(effective).add(1, 'day').toISOString();
    expect(minSwitchOverTime('other', effective, false, known)?.toISOString()).toBe(oneDay);
    expect(minSwitchOverTime('hour-min', effective, false, null)?.toISOString()).toBe(oneDay);
  });
  test('has no minimum with the checkbox set or at threshold', () => {
    expect(minSwitchOverTime('other', effective, true, known)).toBeNull();
    expect(minSwitchOverTime('other', undefined, false, known)).toBeNull();
  });
});

describe('formatOffset', () => {
  test('formats days, hours and minutes', () => {
    expect(formatOffset(dayjs.duration('PT24H'))).toBe('1 day');
    expect(formatOffset(dayjs.duration('PT1H'))).toBe('1 hour');
    expect(formatOffset(dayjs.duration('PT26H'))).toBe('1 day 2 hours');
    expect(formatOffset(dayjs.duration('PT0S'))).toBe('0 minutes');
  });
});
