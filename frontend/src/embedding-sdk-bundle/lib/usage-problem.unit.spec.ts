import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";

import { getSdkUsageProblem } from "./usage-problem";

const EMBEDDING_NOT_ENABLED_OPTIONS = {
  authConfig: { metabaseInstanceUrl: "https://metabase.example.com" },
  isEnabled: false,
  isGuestEmbed: false,
  hasTokenFeature: true,
  session: null,
  isLocalHost: false,
};

describe("getSdkUsageProblem", () => {
  afterEach(() => {
    EMBEDDING_SDK_CONFIG.isPermissionPreview = false;
  });

  it("is no problem in the Preview access frame on localhost without a license", () => {
    EMBEDDING_SDK_CONFIG.isPermissionPreview = true;

    expect(
      getSdkUsageProblem({
        ...EMBEDDING_NOT_ENABLED_OPTIONS,
        hasTokenFeature: false,
        isLocalHost: true,
      }),
    ).toBeNull();
  });

  it("is an error on localhost without a license outside the Preview access frame", () => {
    expect(
      getSdkUsageProblem({
        ...EMBEDDING_NOT_ENABLED_OPTIONS,
        hasTokenFeature: false,
        isLocalHost: true,
      }),
    ).toMatchObject({ type: "SSO_WITHOUT_LICENSE", severity: "error" });
  });
});
