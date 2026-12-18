import type { ExportToPdfParams } from "embedding-sdk-bundle/lib/export-to-pdf";
import type { SdkStore } from "embedding-sdk-bundle/store/types";
import { ensureMetabaseProviderPropsStore } from "embedding-sdk-shared/lib/ensure-metabase-provider-props-store";

import { exportToPdf } from "./export-to-pdf";

type SetupOpts = {
  hasBundleExport: boolean;
};

const setup = ({ hasBundleExport }: SetupOpts) => {
  const bundleCalls: { store: SdkStore; params: ExportToPdfParams }[] = [];
  const bundleExportToPdf =
    (store: SdkStore) => async (params: ExportToPdfParams) => {
      bundleCalls.push({ store, params });
    };

  Object.defineProperty(window, "METABASE_EMBEDDING_SDK_BUNDLE", {
    value: hasBundleExport ? { exportToPdf: bundleExportToPdf } : {},
    configurable: true,
  });

  const reduxStore = { name: "the provider's store" };
  ensureMetabaseProviderPropsStore().updateInternalProps({ reduxStore });

  return { bundleCalls, reduxStore };
};

describe("exportToPdf", () => {
  afterEach(() => {
    delete window.METABASE_EMBEDDING_SDK_BUNDLE;
    ensureMetabaseProviderPropsStore().cleanup();
  });

  it("hands the element and file name to the SDK, with the provider's store", async () => {
    const { bundleCalls, reduxStore } = setup({ hasBundleExport: true });
    const element = document.createElement("div");

    await exportToPdf(element, { fileName: "report.pdf" });

    expect(bundleCalls).toEqual([
      { store: reduxStore, params: { element, fileName: "report.pdf" } },
    ]);
  });

  it("throws when the SDK comes from a Metabase version without it", async () => {
    setup({ hasBundleExport: false });

    await expect(
      exportToPdf(document.createElement("div"), { fileName: "report.pdf" }),
    ).rejects.toThrow("exportToPdf needs the SDK bundle");
  });
});
