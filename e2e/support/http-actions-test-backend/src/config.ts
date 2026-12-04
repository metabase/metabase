export type Config = {
  port: number;
  host: string;
  crmApiToken: string;
  githubToken: string;
  jwtSharedSecret: string;
  jwtAttributeEmail: string;
  jwtAttributeFirstName: string;
  jwtAttributeLastName: string;
  jwtAttributeGroups: string;
  expectedAudience: string | undefined;
};

export const DEFAULT_CONFIG: Config = {
  port: 4600,
  host: "127.0.0.1",
  crmApiToken: "crm-test-token",
  githubToken: "github-test-token",
  jwtSharedSecret: "test-jwt-shared-secret",
  jwtAttributeEmail: "email",
  jwtAttributeFirstName: "first_name",
  jwtAttributeLastName: "last_name",
  jwtAttributeGroups: "groups",
  expectedAudience: undefined,
};

export function configFromEnv(env: NodeJS.ProcessEnv): Config {
  return {
    port: env.PORT === undefined ? DEFAULT_CONFIG.port : Number(env.PORT),
    host: env.HOST ?? DEFAULT_CONFIG.host,
    crmApiToken: env.CRM_API_TOKEN ?? DEFAULT_CONFIG.crmApiToken,
    githubToken: env.GITHUB_TOKEN ?? DEFAULT_CONFIG.githubToken,
    jwtSharedSecret: env.JWT_SHARED_SECRET ?? DEFAULT_CONFIG.jwtSharedSecret,
    jwtAttributeEmail:
      env.JWT_ATTRIBUTE_EMAIL ?? DEFAULT_CONFIG.jwtAttributeEmail,
    jwtAttributeFirstName:
      env.JWT_ATTRIBUTE_FIRSTNAME ?? DEFAULT_CONFIG.jwtAttributeFirstName,
    jwtAttributeLastName:
      env.JWT_ATTRIBUTE_LASTNAME ?? DEFAULT_CONFIG.jwtAttributeLastName,
    jwtAttributeGroups:
      env.JWT_ATTRIBUTE_GROUPS ?? DEFAULT_CONFIG.jwtAttributeGroups,
    expectedAudience: env.EXPECTED_AUDIENCE,
  };
}
