// Must run before any dynamic import(): sets webpack's runtime publicPath so
// on-demand chunks load from the Metabase-hosted SDK asset directory.
// oxfmt-ignore
import "./lib/sdk-public-path";

// Must run before anything reads the `react` external, which resolves to `window.METABASE_REACT`.
// oxfmt-ignore
import "./lib/polyfill-host-react";

// oxfmt-ignore
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";

// Enable SDK mode as we are in the SDK bundle
// This applies to SDK derivatives such as new iframe embedding.
EMBEDDING_SDK_CONFIG.isEmbeddingSdk = true;

// Import the embedding SDK vendors side-effects
// oxfmt-ignore
import "metabase/embedding-sdk/vendors-side-effects";

// Import the EE plugins required by the embedding sdk.
// oxfmt-ignore
import { initializePlugins } from "sdk-ee-plugins";

initializePlugins();

// oxfmt-ignore
import { sdkBundleExports } from "./sdk-bundle-exports";

// oxfmt-ignore
import { defineBuildInfo } from "metabase/embedding-sdk/lib/define-build-info";
// oxfmt-ignore
import { SDK_BUNDLE_LOADED } from "embedding-sdk-shared/constants/event-names";
// oxfmt-ignore
import {
  recordSdkBundleLoaded,
  watchSdkPageVisibility,
} from "./analytics/sdk-first-component-performance/event";

defineBuildInfo("METABASE_EMBEDDING_SDK_BUNDLE_BUILD_INFO");

// Define a global export METABASE_EMBEDDING_SDK_BUNDLE for SDK package
window.METABASE_EMBEDDING_SDK_BUNDLE = sdkBundleExports;

// Signal that the bundle is ready. In the bootstrap flow (chunked loading),
// rspack defers entry execution until all chunks are registered, so this event
// fires only after everything is ready.
try {
  recordSdkBundleLoaded();
  watchSdkPageVisibility();
} catch {
  // Broken analytics code should not break the app
}
document.dispatchEvent(new CustomEvent(SDK_BUNDLE_LOADED));
