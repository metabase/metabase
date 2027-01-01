import { useLazySelector } from "embedding-sdk-package/hooks/private/use-lazy-selector";
import { getWindow } from "embedding-sdk-shared/lib/get-window";

/**
 * Returns the brand and chart colors that an admin chose in the instance's appearance settings.
 * Use it for the parts of a data app that you draw yourself: SDK components already use these colors,
 * unless the app's theme sets its own.
 *
 * Each color is a CSS color, as the admin saved it. `brand` or `charts` is left out while the
 * instance uses Metabase's own, so give each one a fallback.
 *
 * Returns `null` until the SDK is fully loaded and initialized.
 *
 * On a Metabase version older than this hook, it always returns `null` in the dev preview. In a
 * published app, the hook is `undefined` there, because the instance provides this module. Check that
 * it exists before you call it.
 *
 * @function
 * @category useApplicationColors
 */
export const useApplicationColors = () =>
  useLazySelector(
    getWindow()?.METABASE_EMBEDDING_SDK_BUNDLE?.getApplicationColors,
  );
