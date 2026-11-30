import type { SdkStore } from "embedding-sdk-bundle/store/types";
import { getTokenFeature, joinSiteSettingsRequest } from "metabase/settings";
import { saveElementPdf } from "metabase/visualizations/lib/save-dashboard-pdf";

export interface ExportToPdfParams {
  element: HTMLElement;
  fileName: string;
}

/**
 * Downloads `element` as a PDF, with pages cut the way a dashboard's are and the same "Made with Metabase" branding
 * as the instance's other exports. Throws unless a person has just clicked, so an app can't download files on its own.
 */
export const exportToPdf =
  (reduxStore: SdkStore) =>
  async ({ element, fileName }: ExportToPdfParams): Promise<void> => {
    if (!navigator.userActivation.isActive) {
      throw new Error(
        "exportToPdf can only run right after a click, for example in an onClick handler.",
      );
    }

    // An app can be clicked before the SDK has loaded the instance's settings, which hold the whitelabel feature.
    await reduxStore.dispatch(joinSiteSettingsRequest());

    await saveElementPdf({
      element,
      fileName,
      includeBranding: !getTokenFeature(reduxStore.getState(), "whitelabel"),
    });
  };
