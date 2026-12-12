import { type CSSProperties, useId, useMemo } from "react";

import { PublicComponentWrapper } from "embedding-sdk-bundle/components/private/PublicComponentWrapper";
import { SdkError } from "embedding-sdk-bundle/components/private/PublicComponentWrapper/SdkError";
import { useDataAppPath } from "embedding-sdk-bundle/hooks/private/data-apps/use-data-app-path";
import { getIsLocalhost } from "embedding-sdk-bundle/lib/get-is-localhost";
import { useMetabaseProviderPropsStore } from "embedding-sdk-bundle/lib/provider-props-store";
import { useSdkStore } from "embedding-sdk-bundle/store";
import {
  getDataAppEmbedUrl,
  getEmbeddedAppSlugFromPath,
  normalizeDataAppPath,
} from "embedding-sdk-shared/data-apps/embedded-data-app-path";
import { getErrorMessage } from "metabase/api/utils/errors";

import { DataAppFrame } from "./DataAppFrame";

/**
 * @interface
 * @category DataApp
 */
export type DataAppProps = (
  | {
      /**
       * The page the app opens first. It is the app slug with an optional route and query, such as `my-store/orders?active=true`.
       *
       * `DataApp` ignores later changes, including a new app slug. To show another app, change the component's `key`.
       *
       * Pass exactly one of `initialPath` and `path`.
       * To navigate the app from the host, use {@link DataAppProps.path | path} instead.
       **/
      initialPath: string;
      path?: never;
    }
  | {
      initialPath?: never;

      /**
       * The page the host shows in the app. It is the app slug with an optional route and query, such as `my-store/orders?active=true`.
       *
       * Changing only the route or query navigates within the app.
       * Changing the app slug remounts the iframe.
       * The user can still navigate inside the app, for example with a `DataAppLink`.
       *
       * Pass exactly one of `initialPath` and `path`.
       * Pair it with {@link DataAppProps.onPathChange | onPathChange} so `path` follows that navigation.
       * Otherwise, setting `path` back to an earlier page does nothing, because the prop does not change.
       **/
      path: string;
    }
) & {
  /**
   * Called with the new path whenever the app's page changes, for example
   * when the user clicks a `DataAppLink`.
   *
   * The path has the same format as `path`, such as `my-store/orders/42?tab=items`.
   *
   * It is not called when the host changes the `path` prop.
   *
   * With `path`, pass each reported path back to it unchanged, directly or through your router.
   * `DataApp` does not navigate the app when a reported path comes back, even late.
   * A changed path, such as one with a re-encoded query, navigates the app.
   *
   * @example
   * ```tsx
   * const [path, setPath] = useState("my-store/orders");
   *
   * <>
   *   <button onClick={() => setPath("my-store/orders")}>Orders</button>
   *   <DataApp path={path} onPathChange={setPath} />
   * </>
   * ```
   **/
  onPathChange?: (path: string) => void;

  className?: string;
  style?: CSSProperties;

  width?: CSSProperties["width"];
  height?: CSSProperties["height"];
};

/** Embed an existing data app by iframe. */
export const DataApp = (props: DataAppProps) => (
  <PublicComponentWrapper height={props.height} width={props.width}>
    <DataAppInner {...props} />
  </PublicComponentWrapper>
);

function DataAppInner({
  initialPath,
  path: controlledPath,
  ...props
}: DataAppProps) {
  const path = useDataAppPath({ initialPath, path: controlledPath });
  const hasOnePathProp =
    (initialPath === undefined) !== (controlledPath === undefined);

  const {
    state: { props: providerProps },
  } = useMetabaseProviderPropsStore();

  const id = useId();
  const reduxStore = useSdkStore();

  const authConfig = providerProps?.authConfig;
  const instanceUrl = authConfig?.metabaseInstanceUrl;

  const route = useMemo(() => {
    if (!instanceUrl) {
      return null;
    }

    if (!hasOnePathProp || path === undefined) {
      return {
        error:
          "Pass either initialPath or path to the DataApp component, not both.",
      };
    }

    try {
      const slug = getEmbeddedAppSlugFromPath(path);

      if (!slug) {
        return { error: "A valid data app path must be provided." };
      }

      const url = getDataAppEmbedUrl(instanceUrl, path);

      // Enable parallel loading of multiple data app embeds on the same page
      url.searchParams.set("embed-js-identifier", `react-data-app-${id}`);

      return {
        // Remount the iframe only when the app slug or instance URL changes.
        // Route and query changes trigger client-side routing instead.
        frameKey: getDataAppEmbedUrl(instanceUrl, slug).href,

        initialSrc: url.href,
        origin: url.origin,
        path: normalizeDataAppPath(path),
        slug,
      };
    } catch (error) {
      return { error: getErrorMessage(error, String(error)) };
    }
  }, [instanceUrl, hasOnePathProp, path, id]);

  if (authConfig?.isGuest) {
    return <SdkError message="Guest embeds are not supported for data apps." />;
  }

  if (authConfig?.apiKey && !getIsLocalhost()) {
    return (
      <SdkError message="Using an API key in production is not allowed." />
    );
  }

  if (route?.error !== undefined) {
    return <SdkError message={route.error} />;
  }

  if (!route || !authConfig) {
    return null;
  }

  return (
    <DataAppFrame
      key={route.frameKey}
      {...props}
      path={route.path}
      slug={route.slug}
      isPathControlled={controlledPath !== undefined}
      origin={route.origin}
      initialSrc={route.initialSrc}
      authConfig={authConfig}
      store={reduxStore}
      locale={providerProps?.locale}
    />
  );
}
