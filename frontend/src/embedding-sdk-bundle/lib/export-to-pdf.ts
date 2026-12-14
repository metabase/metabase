import type { SdkStore } from "embedding-sdk-bundle/store/types";
import { getTokenFeature, joinSiteSettingsRequest } from "metabase/settings";
import { saveElementPdf } from "metabase/visualizations/lib/save-dashboard-pdf";

export interface ExportToPdfParams {
  element: HTMLElement;
  fileName: string;
}

export const exportToPdf =
  (reduxStore: SdkStore) =>
  async ({ element, fileName }: ExportToPdfParams): Promise<void> => {
    if (!navigator.userActivation.isActive) {
      throw new Error(
        "exportToPdf can only run right after a click, for example in an onClick handler.",
      );
    }

    await reduxStore.dispatch(joinSiteSettingsRequest());

    await saveElementPdf({
      element,
      fileName,
      includeBranding: !getTokenFeature(reduxStore.getState(), "whitelabel"),
    });
  };
