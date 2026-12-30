import { ensureMetabaseProviderPropsStore } from "embedding-sdk-package/lib/provider-props-store";
import { getWindow } from "embedding-sdk-shared/lib/get-window";

export interface ExportToPdfOptions {
  /** The downloaded file's name, for example `report.pdf`. */
  fileName: string;
}

/**
 * Downloads part of a data app as a PDF file.
 *
 * Data apps run in a sandbox that blocks what PDF libraries rely on: an `<iframe>` to render the page and a link to
 * download the file. This runs outside the sandbox and saves `element` the way Metabase saves a dashboard: as an image
 * of the page, cut into pages between `element`'s children or between the rows of a table, with the same branding as
 * the instance's other exports.
 *
 * Call it from a click handler: it throws unless a person has just clicked. It also throws until the SDK has loaded.
 */
export async function exportToPdf(
  element: HTMLElement,
  { fileName }: ExportToPdfOptions,
): Promise<void> {
  const { reduxStore } =
    ensureMetabaseProviderPropsStore().getState().internalProps;
  const bundleExportToPdf =
    getWindow()?.METABASE_EMBEDDING_SDK_BUNDLE?.exportToPdf;

  if (!reduxStore || !bundleExportToPdf) {
    throw new Error(
      "exportToPdf needs the SDK bundle, which hasn't loaded yet or comes from a version without it.",
    );
  }

  await bundleExportToPdf(reduxStore)({ element, fileName });
}
