import { PLUGIN_METABOT_DOCTOR, reinitialize } from "metabase/plugins";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { TroubleshootingChat } from "./components/TroubleshootingChat";

import { initializePlugin } from "./index";

jest.mock("metabase-enterprise/settings", () => ({
  hasPremiumFeature: jest.fn(),
}));

const mockHasPremiumFeature = jest.mocked(hasPremiumFeature);

describe("metabase-enterprise/metabot initializePlugin", () => {
  afterEach(() => {
    jest.clearAllMocks();
    reinitialize();
  });

  it("leaves the OSS troubleshooting chat without the metabot-doctor feature", () => {
    mockHasPremiumFeature.mockReturnValue(false);

    initializePlugin();

    expect(PLUGIN_METABOT_DOCTOR.TroubleshootingChat).not.toBe(
      TroubleshootingChat,
    );
  });

  it("registers the troubleshooting chat with the metabot-doctor feature", () => {
    mockHasPremiumFeature.mockImplementation(
      (feature) => feature === "metabot-doctor",
    );

    initializePlugin();

    expect(PLUGIN_METABOT_DOCTOR.TroubleshootingChat).toBe(TroubleshootingChat);
  });
});
