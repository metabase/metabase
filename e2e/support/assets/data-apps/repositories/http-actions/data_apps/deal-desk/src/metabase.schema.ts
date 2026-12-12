export const crm = {
  entityId: "crmservicehttpaction1",
} as const;

export const slack = {
  entityId: "IV7OKnQHmFV6Q2_ugBPA_",
} as const;

export const schema = {
  schemaVersion: 3,
  generatedAt: "2026-12-12T00:00:00Z",
  metabase: {
    instanceUrl: "http://localhost:4000",
  },
  tables: {},
  metrics: {},
  services: {
    crm,
    slack,
  },
} as const;
