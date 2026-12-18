import { once } from "underscore";

import type { MetabaseProviderProps } from "embedding-sdk-bundle/types/metabase-provider";
import { MetabaseProvider } from "embedding-sdk-package/components/public/MetabaseProvider/MetabaseProvider";
import { SdkThemeProviderWithStore } from "embedding-sdk-package/data-apps/dev/components/SdkThemeProviderWithStore/SdkThemeProviderWithStore";
import { ensureMetabaseProviderPropsStore } from "embedding-sdk-shared/lib/ensure-metabase-provider-props-store";
// eslint-disable-next-line metabase/no-external-references-for-sdk-package-code -- the guard `createDataAppSandbox` installs, which this entry already ships
import { hostRealmElementGuard } from "metabase-enterprise/data-apps/sandbox/host-element-guard";

const registerDataAppDevContext = once(
  (appSlug: string, runnableActions: string[]) => {
    ensureMetabaseProviderPropsStore().updateInternalProps({
      dataApp: {
        name: appSlug,
        isDev: true,
        exportIframeGrant: hostRealmElementGuard.withIframeGrant,
        runnableActions,
      },
    });
  },
);

export type DataAppDevProviderProps = MetabaseProviderProps & {
  appSlug: string;
  /** The entity IDs of the HTTP actions the app's `data_app.yaml` allows. */
  runnableActions?: string[];
};

const NO_ACTIONS: string[] = [];

export const DataAppDevProvider = ({
  appSlug,
  runnableActions = NO_ACTIONS,
  children,
  ...props
}: DataAppDevProviderProps) => {
  registerDataAppDevContext(appSlug, runnableActions);

  return (
    <MetabaseProvider {...props}>
      <SdkThemeProviderWithStore theme={props.theme}>
        {children}
      </SdkThemeProviderWithStore>
    </MetabaseProvider>
  );
};
