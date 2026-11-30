import { setupPropertiesEndpoints } from "__support__/server-mocks";
import { getSdkStore } from "embedding-sdk-bundle/store";
import type * as Settings from "metabase/settings";
import { getTokenFeature, refetchSiteSettings } from "metabase/settings";
import { saveElementPdf } from "metabase/visualizations/lib/save-dashboard-pdf";
import {
  createMockSettings,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { exportToPdf } from "./export-to-pdf";

// html2canvas and jsPDF don't run in jsdom; the PDF itself is covered by the data-app e2e.
jest.mock("metabase/visualizations/lib/save-dashboard-pdf", () => ({
  saveElementPdf: jest.fn(),
}));

jest.mock("metabase/settings", () => ({
  ...jest.requireActual<typeof Settings>("metabase/settings"),
  getTokenFeature: jest.fn(),
}));

type SetupOpts = {
  isRightAfterClick: boolean;
  isWhitelabeled?: boolean;
};

const setup = ({ isRightAfterClick, isWhitelabeled = false }: SetupOpts) => {
  Object.defineProperty(navigator, "userActivation", {
    value: { isActive: isRightAfterClick },
    configurable: true,
  });
  jest.mocked(getTokenFeature).mockReturnValue(isWhitelabeled);

  const element = document.createElement("div");

  return {
    element,
    run: () => exportToPdf(getSdkStore())({ element, fileName: "report.pdf" }),
  };
};

describe("exportToPdf", () => {
  afterEach(() => {
    jest.clearAllMocks();
  });

  it("saves the element with the instance's export branding right after a click", async () => {
    const { element, run } = setup({ isRightAfterClick: true });

    await run();

    expect(saveElementPdf).toHaveBeenCalledTimes(1);
    expect(saveElementPdf).toHaveBeenCalledWith({
      element,
      fileName: "report.pdf",
      includeBranding: true,
    });
  });

  it("leaves the branding out on a whitelabeled instance", async () => {
    const { element, run } = setup({
      isRightAfterClick: true,
      isWhitelabeled: true,
    });

    await run();

    expect(getTokenFeature).toHaveBeenCalledWith(
      expect.anything(),
      "whitelabel",
    );
    expect(saveElementPdf).toHaveBeenCalledWith({
      element,
      fileName: "report.pdf",
      includeBranding: false,
    });
  });

  it("reads the whitelabel feature once the settings request in flight has loaded it", async () => {
    const { element } = setup({ isRightAfterClick: true });
    jest
      .mocked(getTokenFeature)
      .mockImplementation(
        jest.requireActual<typeof Settings>("metabase/settings")
          .getTokenFeature,
      );
    setupPropertiesEndpoints(
      createMockSettings({
        "token-features": createMockTokenFeatures({ whitelabel: true }),
      }),
    );
    const store = getSdkStore();
    // The SDK has asked for the settings, and the response hasn't arrived yet.
    const settingsRequest = store.dispatch(refetchSiteSettings());

    await exportToPdf(store)({ element, fileName: "report.pdf" });

    expect(saveElementPdf).toHaveBeenCalledWith({
      element,
      fileName: "report.pdf",
      includeBranding: false,
    });
    settingsRequest.unsubscribe();
  });

  it("refuses to run unless a person has just clicked", async () => {
    const { run } = setup({ isRightAfterClick: false });

    await expect(run()).rejects.toThrow(
      "exportToPdf can only run right after a click",
    );
    expect(saveElementPdf).not.toHaveBeenCalled();
  });
});
