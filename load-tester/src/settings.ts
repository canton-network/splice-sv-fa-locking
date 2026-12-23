// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';

import { featuredAppKind } from './client/validator/models';

const oAuthSchema = z.object({
  kind: z.literal('oauth'),
  oauthDomain: z.string().min(1),
  oauthClientId: z.string().min(1),
  audience: z.string().min(1),
  managementApi: z.object({
    clientId: z.string().min(1),
    clientSecret: z.string().min(1),
  }),
  admin: z.object({
    email: z.string().email(),
    password: z.string().min(1),
  }),
  usersPassword: z.string().min(1),
});

const selfSignedSchema = z.object({
  kind: z.literal('self-signed'),
  user: z.string().min(1),
  audience: z.string().min(1),
  secret: z.string().min(1),
});

const validatorSchema = z.object({
  walletBaseUrl: z.string().min(1),
  auth: z.discriminatedUnion('kind', [oAuthSchema, selfSignedSchema]),
});

export const configSchema = z
  .object({
    isDevNet: z
      .boolean()
      .or(z.enum(['true', 'false', '1', '0', '']).transform(val => val === 'true' || val === '1')),
    usersPerValidator: z.number().min(1),
    // Featured app rights of the users of each validator: user i gets the right in entry i,
    // users without an entry are not featured. Unset fields are left to the Daml defaults.
    featuredAppRights: z.array(
      z.object({
        kind: featuredAppKind.optional(),
        weight: z.number().min(0).optional(),
        // Ops parties, as indices of other users of the same validator
        parties: z.array(z.number().int().min(0)).max(10).optional(),
      }),
    ),
    validators: z.array(validatorSchema).min(1),
    test: z.object({
      duration: z.string().min(1),
      iterationsPerMinute: z.coerce.number().min(1),
      preAllocatedVUs: z.coerce.number().default(20),
      maxVUs: z.coerce.number().default(100),
    }),
    adaptiveScenario: z.object({
      enabled: z.boolean(),
      maxVUs: z.number(),
    }),
    // Paymaster user configuration. Feature off when unset. Requires a pre-provisioned
    // DedicatedSynchronizer on the cluster whose config.paymaster matches this user.
    paymaster: z
      .object({
        // Index into validators[0].userTokens for the paymaster user. Must be
        // < usersPerValidator. Scope choice: one paymaster per deployment,
        // always on validators[0]; multiple paymasters are not modeled.
        userIndex: z.number().int().min(0),
        // Synchronizer id the paymaster reports against. Must match the DedicatedSynchronizer
        // provisioned via `cncluster vote_for_register_synchronizer` with this user as paymaster.
        synchronizerId: z.string().min(1),
        // Per-iteration probability of the paymaster user submitting a report instead of the
        // usual transfer. Low values (0.01-0.1) keep paymaster activity flowing without
        // distorting transfer-throughput metrics.
        reportProbability: z.number().min(0).max(1).default(0.05),
        // Synthetic bytes each report claims. Each report burns
        // reportBytes * trafficPrice / amuletPrice CC at the Global list price; also drives
        // the per-report PaymasterPurchaseReceipt activity magnitude.
        reportBytes: z.number().int().min(1).default(1024),
      })
      .optional(),
  })
  .superRefine((c, ctx) => {
    if (c.featuredAppRights.length > c.usersPerValidator) {
      ctx.addIssue({
        code: z.ZodIssueCode.custom,
        message: 'featuredAppRights has more entries than usersPerValidator',
      });
    }
    c.featuredAppRights.forEach(({ parties = [] }, i) => {
      if (
        new Set(parties).size !== parties.length ||
        parties.some(p => p === i || p >= c.usersPerValidator)
      ) {
        ctx.addIssue({
          code: z.ZodIssueCode.custom,
          message: `featuredAppRights[${i}].parties must be distinct indices of other users`,
        });
      }
    });
    if (c.paymaster !== undefined && c.paymaster.userIndex >= c.usersPerValidator) {
      ctx.addIssue({
        code: z.ZodIssueCode.custom,
        message: 'paymaster.userIndex must be < usersPerValidator',
      });
    }
  });

export type Config = z.infer<typeof configSchema>;

const config: Config = configSchema.parse(JSON.parse(__ENV.EXTERNAL_CONFIG));

export default {
  ...config,
  options: {
    scenarios: {
      ...(config.adaptiveScenario.enabled
        ? {
            adaptive_load: {
              executor: 'externally-controlled',
              vus: 1,
              maxVUs: config.adaptiveScenario.maxVUs,
              duration: config.test.duration,
            },
          }
        : {}),
      generate_load: {
        executor: 'constant-arrival-rate',

        // How long the test lasts
        duration: config.test.duration,

        // How many iterations per timeUnit
        rate: config.test.iterationsPerMinute,
        timeUnit: '1m',

        preAllocatedVUs: config.test.preAllocatedVUs,
        maxVUs: config.test.maxVUs,
      },
    },
  },
};
