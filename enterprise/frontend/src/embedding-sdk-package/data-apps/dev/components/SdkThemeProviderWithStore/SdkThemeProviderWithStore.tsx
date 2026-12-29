import type { PropsWithChildren } from "react";

import { useMetabaseProviderPropsStore } from "embedding-sdk-package/lib/provider-props-store";
import { getWindow } from "embedding-sdk-shared/lib/get-window";
import type { MetabaseEmbeddingTheme } from "metabase/embedding-sdk/theme";

export const SdkThemeProviderWithStore = ({
  theme,
  children,
}: PropsWithChildren<{ theme?: MetabaseEmbeddingTheme }>) => {
  const {
    state: {
      internalProps: { reduxStore },
    },
  } = useMetabaseProviderPropsStore();

  const BundleSdkThemeProviderWithStore =
    getWindow()?.METABASE_EMBEDDING_SDK_BUNDLE?.SdkThemeProviderWithStore;

  // Rendering the children before the store exists would mount the app outside
  // the bundle's provider, and React would remount it when the provider arrives.
  if (!reduxStore) {
    return null;
  }

  if (!BundleSdkThemeProviderWithStore) {
    return <>{children}</>;
  }

  return (
    <BundleSdkThemeProviderWithStore store={reduxStore} theme={theme}>
      {children}
    </BundleSdkThemeProviderWithStore>
  );
};
