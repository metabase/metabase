import type { SdkIframeEmbedSetupSettings } from "metabase/embedding/embedding-iframe-sdk-setup/types";

import { getEmbedCustomElementSnippet } from "./embed-snippet";

const TOKEN_ATTRIBUTE = 'token="YOUR_SIGNED_EMBED_TOKEN"';
const PLACEHOLDER_COMMENT = "YOUR_SIGNED_EMBED_TOKEN is a placeholder.";

describe("getEmbedCustomElementSnippet", () => {
  it("adds the placeholder token to a guest dashboard embed", () => {
    const settings: SdkIframeEmbedSetupSettings = {
      componentName: "metabase-dashboard",
      dashboardId: 1,
      isGuest: true,
    };

    const snippet = getEmbedCustomElementSnippet({
      settings,
      experience: "dashboard",
    });

    expect(snippet).toContain(PLACEHOLDER_COMMENT);
    expect(snippet).toContain(`<metabase-dashboard ${TOKEN_ATTRIBUTE}`);
  });

  it("adds the placeholder token to a guest question embed", () => {
    const settings: SdkIframeEmbedSetupSettings = {
      componentName: "metabase-question",
      questionId: 1,
      isGuest: true,
    };

    const snippet = getEmbedCustomElementSnippet({
      settings,
      experience: "chart",
    });

    expect(snippet).toContain(PLACEHOLDER_COMMENT);
    expect(snippet).toContain(`<metabase-question ${TOKEN_ATTRIBUTE}`);
  });

  it("adds no token when the embed is not a guest embed", () => {
    const settings: SdkIframeEmbedSetupSettings = {
      componentName: "metabase-dashboard",
      dashboardId: 1,
      isGuest: false,
    };

    const snippet = getEmbedCustomElementSnippet({
      settings,
      experience: "dashboard",
    });

    expect(snippet).toBe(
      '<metabase-dashboard dashboard-id="1"></metabase-dashboard>',
    );
  });

  it("adds no token to a guest embed that is not a question or a dashboard", () => {
    const settings: SdkIframeEmbedSetupSettings = {
      componentName: "metabase-browser",
      initialCollection: "root",
      isGuest: true,
    };

    const snippet = getEmbedCustomElementSnippet({
      settings,
      experience: "browser",
    });

    expect(snippet).not.toContain("token");
    expect(snippet).not.toContain("placeholder");
  });
});
