/* eslint-disable @typescript-eslint/no-unsafe-assignment, @typescript-eslint/no-unsafe-call -- FIXME: any-typed values */
import type {
  CreateCustomVisualizationProps,
  CustomVisualization,
  CustomVisualizationProps,
  CustomVisualizationSettingDefinition,
} from "custom-viz";
import type { CSSProperties } from "react";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { t } from "ttag";

import { api } from "metabase/api/client";
import { ExplicitSize } from "metabase/common/components/ExplicitSize";
import { type ToastArgs, useToast } from "metabase/common/hooks";
import type { IconData } from "metabase/common/utils/icon";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import { useEmbeddingEntityContext } from "metabase/embedding/context";
import {
  type LoadCustomVizPluginForDisplayResult,
  PLUGIN_CUSTOM_VIZ,
} from "metabase/plugins";
import type { DispatchFn } from "metabase/redux/hooks";
import { getSubpathSafeUrl } from "metabase/urls";
import { measureText } from "metabase/utils/measure-text";
import { retry } from "metabase/utils/retry";
import {
  getCustomPluginIdentifier,
  getPluginAssetUrl,
} from "metabase/visualizations/custom-visualizations/custom-viz-utils";
import { useBrowserRenderingContext } from "metabase/visualizations/hooks/use-browser-rendering-context";
import type { VisualizationProps } from "metabase/visualizations/types/visualization";
import {
  getCustomVizSettingKeyPrefix,
  registerVisualization,
  visualizations,
} from "metabase/viz-core";
import { useListCustomVizPluginsQuery } from "metabase-enterprise/api";
import { customVizPluginApi } from "metabase-enterprise/api/custom-viz-plugin";
import type {
  CustomVizPluginId,
  CustomVizPluginRuntime,
  VisualizationDisplay,
} from "metabase-types/api";
import type { EntityToken } from "metabase-types/api/entity";
import { isObject } from "metabase-types/guards";
import { isCustomVizDisplay } from "metabase-types/guards/visualization";

import { type PluginClickObject, toHostClickObject } from "./click-object";
import { applyDefaultVisualizationProps } from "./custom-viz-common";
import { ensureVizApi } from "./custom-viz-globals";
import { type PluginHoverObject, toHostHoverObject } from "./hover-object";
import { toPluginSeries, toPluginSettings } from "./plugin-view";
import type { SandboxMode } from "./sandbox";
import { usePluginMount } from "./use-plugin-mount";
import { reportUnavailableCustomVizPlugin } from "./utils/unavailable-toast";

const loadedPlugins = new Map<
  CustomVizPluginId,
  { identifier: VisualizationDisplay; hash: string | null }
>();

const failedPluginHashes = new Map<
  CustomVizPluginId,
  CustomVizPluginRuntime["bundle_hash"]
>();

// Monotonic per-plugin load counters for latest-wins ordering of overlapping
// dev reloads.
const loadStartedSeqByPluginId = new Map<CustomVizPluginId, number>();
const loadAppliedSeqByPluginId = new Map<CustomVizPluginId, number>();

const inFlightPluginLoads = new Map<
  CustomVizPluginId,
  {
    hash: string | null;
    bundleUrl: string;
    promise: Promise<VisualizationDisplay | null>;
  }
>();

// Each guest token has its own plugin list, but all embeds of an SDK page share
// the visualizations registry: these are the mounted charts that still need a
// display.
const guestChartsByDisplay = new Map<VisualizationDisplay, Set<symbol>>();
// Charts whose list lacks the display while one of the above keeps it: each is
// told once the last of those is gone.
const waitingChartsByDisplay = new Map<VisualizationDisplay, Set<() => void>>();

/**
 * Unregisters a display that the list of a guest token no longer has, unless
 * another guest embed on the page still shows it. Returns `true` until that is
 * settled, so that the chart mounts again with its fallback.
 */
function useReleaseGuestDisplay(
  token: EntityToken | null | undefined,
  display: string | undefined,
  plugins: CustomVizPluginRuntime[] | undefined,
): boolean {
  const guestDisplay =
    token && plugins && isCustomVizDisplay(display) ? display : undefined;
  const isListed = Boolean(
    plugins?.some((plugin) => getCustomPluginIdentifier(plugin) === display),
  );
  const [attempt, setAttempt] = useState(0);
  const missingKey =
    guestDisplay && !isListed ? `${token}:${guestDisplay}:${attempt}` : null;
  const [settledKey, setSettledKey] = useState<string | null>(null);

  useEffect(() => {
    if (!guestDisplay) {
      return;
    }
    const charts = guestChartsByDisplay.get(guestDisplay) ?? new Set();
    if (isListed) {
      const chart = Symbol(guestDisplay);
      guestChartsByDisplay.set(guestDisplay, charts.add(chart));
      setSettledKey(null);
      return () => {
        charts.delete(chart);
        if (charts.size === 0) {
          waitingChartsByDisplay.get(guestDisplay)?.forEach((retry) => retry());
        }
      };
    }
    setSettledKey(missingKey);
    if (charts.size === 0) {
      unregisterCustomVizDisplay(guestDisplay);
      return;
    }
    const waiting = waitingChartsByDisplay.get(guestDisplay) ?? new Set();
    const retry = () => setAttempt((count) => count + 1);
    waitingChartsByDisplay.set(guestDisplay, waiting.add(retry));
    return () => {
      waiting.delete(retry);
    };
  }, [guestDisplay, isListed, missingKey]);

  return missingKey !== null && missingKey !== settledKey;
}

/**
 * Remove a previously-loaded custom-viz display from the global
 * visualizations registry and drop its load/failure cache entries, so a
 * question with this display falls back to the default visualization on
 * the next render (and a future `loadCustomVizPlugin` call re-fetches
 * and re-registers instead of returning the cached registration).
 */
export function unregisterCustomVizDisplay(display: VisualizationDisplay) {
  if (visualizations.has(display)) {
    visualizations.delete(display);
    for (const [id, entry] of loadedPlugins) {
      if (entry.identifier === display) {
        PLUGIN_CUSTOM_VIZ.releaseCustomVizAsset(id);
        loadedPlugins.delete(id);
        failedPluginHashes.delete(id);
        loadStartedSeqByPluginId.delete(id);
        loadAppliedSeqByPluginId.delete(id);
      }
    }
  }
}

/**
 * Hook that fetches the list of active custom visualization plugins. In a
 * guest embed, only those of its signed question or dashboard.
 */
export function useCustomVizPlugins({
  enabled = true,
}: { enabled?: boolean } = {}) {
  const { token, uuid } = useEmbeddingEntityContext();
  // A token outside the SDK belongs to a legacy static embed
  const isPublicOrStaticEmbed = Boolean(uuid || (token && !isEmbeddingSdk()));
  const shouldLoad = enabled && !isPublicOrStaticEmbed;
  const {
    data: plugins,
    isLoading,
    isError,
  } = useListCustomVizPluginsQuery(token ?? undefined, { skip: !shouldLoad });

  return { plugins, isLoading, isError, disabled: isPublicOrStaticEmbed };
}

/**
 * Dev mode: listen for Server-Sent Events proxied through the Metabase backend.
 * The SSE proxy endpoint is at /api/ee/custom-viz-plugin/:id/dev-sse, which
 * forwards events from the dev server's /__sse endpoint. This avoids the need
 * for a CSP exception for the dev server origin.
 */
function useCustomVizDevReload(
  display: string | undefined,
  plugins: CustomVizPluginRuntime[] | undefined,
  setLoading: (loading: boolean) => void,
  onMessage: (toast: ToastArgs) => void,
  sandboxMode: SandboxMode = "hosted",
) {
  useEffect(() => {
    if (!isCustomVizDisplay(display) || !plugins) {
      return;
    }

    const identifier = display.slice("custom:".length);
    const plugin = plugins.find((p) => p.identifier === identifier);
    if (!plugin?.dev_bundle_url) {
      return;
    }

    const sseUrl = getSubpathSafeUrl(
      `/api/ee/custom-viz-plugin/${plugin.id}/dev-sse`,
    );

    const eventSource = new EventSource(sseUrl);

    eventSource.addEventListener("message", async () => {
      // eslint-disable-next-line no-console
      console.log(
        `[custom-viz] Dev server rebuilt "${plugin.display_name}", reloading…`,
      );
      setLoading(true);
      try {
        await loadCustomVizPlugin(plugin, {
          cacheBustSuffix: `?t=${Date.now()}`,
          onMessage,
          sandboxMode,
        });
      } finally {
        setLoading(false);
      }
    });

    eventSource.addEventListener("error", () => {
      // SSE auto-reconnects; nothing to do
    });

    return () => {
      eventSource.close();
    };
  }, [display, onMessage, plugins, setLoading, sandboxMode]);
}

export type UseAutoLoadCustomVizPluginOptions = {
  sandboxMode?: SandboxMode;
  onMessage?: (toast: ToastArgs) => void;
};

/**
 * Hook that auto-loads a custom viz plugin bundle when the current display
 * type starts with "custom:". Returns `true` while loading so the caller
 * can show a spinner instead of rendering the (not-yet-registered) viz.
 *
 * For plugins with `dev_bundle_url` set, polls the bundle endpoint via HEAD
 * every 2s and reloads when the ETag changes.
 */
export function useAutoLoadCustomVizPlugin(
  display: string | undefined,
  options: UseAutoLoadCustomVizPluginOptions = {},
): {
  loading: boolean;
} {
  const { sandboxMode = "hosted" } = options;
  const { token } = useEmbeddingEntityContext();
  const { plugins, isError, disabled } = useCustomVizPlugins({
    // a guest embed that shows no custom viz must not request the list
    enabled: !token || isCustomVizDisplay(display),
  });
  const [sendToast] = useToast();
  const onMessage = options.onMessage ?? sendToast;
  const [loading, setLoadingState] = useState(false);
  const loadingRef = useRef<string | null>(null);

  const loadingCountRef = useRef(0);
  const setLoading = useCallback((isLoading: boolean) => {
    loadingCountRef.current = Math.max(
      0,
      loadingCountRef.current + (isLoading ? 1 : -1),
    );
    setLoadingState(loadingCountRef.current > 0);
  }, []);

  const load = useCallback(
    async (pluginToLoad: CustomVizPluginRuntime) => {
      const identifier = getCustomPluginIdentifier(pluginToLoad);
      if (loadingRef.current === identifier) {
        return;
      }
      const existing = loadedPlugins.get(pluginToLoad.id);
      if (
        existing &&
        existing.hash === (pluginToLoad.bundle_hash ?? null) &&
        !pluginToLoad.dev_bundle_url
      ) {
        return;
      }
      loadingRef.current = identifier;
      setLoading(true);
      try {
        await loadCustomVizPlugin(pluginToLoad, {
          onMessage,
          sandboxMode,
        });
      } finally {
        loadingRef.current = null;
        setLoading(false);
      }
    },
    [onMessage, sandboxMode, setLoading],
  );

  useEffect(() => {
    if (!isCustomVizDisplay(display) || !plugins) {
      return;
    }

    const identifier = display.slice("custom:".length);
    const plugin = plugins.find((p) => p.identifier === identifier);
    if (!plugin) {
      return;
    }
    load(plugin);
  }, [display, plugins, load]);

  useCustomVizDevReload(display, plugins, setLoading, onMessage, sandboxMode);
  const isReleasing = useReleaseGuestDisplay(token, display, plugins);

  // `loading` state drives re-renders when async load completes.
  // Without it, the Map-based check alone wouldn't trigger a re-render.
  if (loading) {
    return { loading: true };
  }

  const needsCustomViz = isCustomVizDisplay(display);

  /**
   * Short-circuit if custom-viz plugins are disabled (public links and legacy
   * static embeds), or if their list can't be loaded.
   */
  if (disabled || (isError && !plugins)) {
    return { loading: false };
  }

  // Plugin list loaded but no matching plugin found — the custom viz was
  // disabled or removed. Drop the cached registration so questions using this
  // display fall back to the default visualization on subsequent
  // renders, even within the same SPA session.
  if (
    needsCustomViz &&
    plugins &&
    !plugins.find((p) => `custom:${p.identifier}` === display)
  ) {
    // another guest embed may still show it, see `useReleaseGuestDisplay`
    if (!token) {
      unregisterCustomVizDisplay(display);
    }
    return { loading: isReleasing };
  }

  const matchedPlugin = needsCustomViz
    ? plugins?.find((p) => getCustomPluginIdentifier(p) === display)
    : undefined;

  // A plugin is "ready" when we've either loaded its bundle or recorded a
  // failure for the current bundle hash. Failed plugins resolve to
  // loading: false so the visualization registry falls back to the default
  // instead of spinning forever.
  const isReady = (() => {
    if (!matchedPlugin) {
      return false;
    }
    const loadedHash = loadedPlugins.get(matchedPlugin.id)?.hash;
    const failedHash = failedPluginHashes.get(matchedPlugin.id);
    if (loadedHash === undefined && failedHash === undefined) {
      return false;
    }
    // Another guest embed may have loaded a bundle newer than the one in this
    // token's list, and nothing would load the older one again.
    if (token) {
      return true;
    }
    const currentHash = matchedPlugin.bundle_hash ?? null;
    return currentHash === loadedHash || currentHash === failedHash;
  })();

  return { loading: needsCustomViz && !isReady };
}

export type LoadCustomVizPluginOptions = {
  cacheBustSuffix?: string;
  onMessage?: (toast: ToastArgs) => void;
  sandboxMode?: SandboxMode;
};

class BundleFetchError extends Error {
  constructor(readonly status: number) {
    super(`HTTP ${status}`);
    this.name = "BundleFetchError";
  }
}

/**
 * Dynamically load a custom viz plugin bundle, call its factory,
 * decompose the returned definition, and register it as a Metabase
 * visualization. Returns the registered identifier (CardDisplayType).
 */
export async function loadCustomVizPlugin(
  plugin: CustomVizPluginRuntime,
  options: LoadCustomVizPluginOptions = {},
): Promise<VisualizationDisplay | null> {
  const currentHash = plugin.bundle_hash ?? null;
  const isFreshLoadForced = Boolean(
    plugin.dev_bundle_url || options.cacheBustSuffix,
  );

  if (isFreshLoadForced) {
    return fetchAndRegisterCustomVizPlugin(plugin, options);
  }

  const existing = loadedPlugins.get(plugin.id);
  if (existing && existing.hash === currentHash) {
    return existing.identifier;
  }

  const inFlight = inFlightPluginLoads.get(plugin.id);
  if (inFlight && inFlight.hash === currentHash) {
    const display = await inFlight.promise;
    // each guest has its own url, so the failure of one says nothing about the
    // next
    return display || inFlight.bundleUrl === plugin.bundle_url
      ? display
      : loadCustomVizPlugin(plugin, options);
  }

  const promise = fetchAndRegisterCustomVizPlugin(plugin, options);
  inFlightPluginLoads.set(plugin.id, {
    hash: currentHash,
    bundleUrl: plugin.bundle_url,
    promise,
  });
  try {
    const display = await promise;
    // a newer bundle requested meanwhile makes this one register nothing
    const latest = inFlightPluginLoads.get(plugin.id);
    return latest && latest.promise !== promise
      ? await latest.promise
      : display;
  } finally {
    if (inFlightPluginLoads.get(plugin.id)?.promise === promise) {
      inFlightPluginLoads.delete(plugin.id);
    }
  }
}

async function fetchAndRegisterCustomVizPlugin(
  plugin: CustomVizPluginRuntime,
  options: LoadCustomVizPluginOptions,
): Promise<VisualizationDisplay | null> {
  const { cacheBustSuffix, onMessage, sandboxMode = "hosted" } = options;
  const currentHash = plugin.bundle_hash ?? null;

  ensureVizApi();

  const loadSeq = (loadStartedSeqByPluginId.get(plugin.id) ?? 0) + 1;
  loadStartedSeqByPluginId.set(plugin.id, loadSeq);

  try {
    const params: Record<string, string> = {};
    if (cacheBustSuffix) {
      params.t = Date.now().toString();
    } else if (currentHash) {
      params.v = currentHash;
    }

    const fetchBundle = async () => {
      const res = await api.fetch({
        method: "GET",
        url: plugin.bundle_url,
        params,
        cache: "no-store",
      });
      if (!res.ok) {
        throw new BundleFetchError(res.status);
      }
      return res;
    };
    const isLatest = () => loadStartedSeqByPluginId.get(plugin.id) === loadSeq;

    const res = await retry(fetchBundle, {
      maxRetries: plugin.dev_bundle_url ? 4 : 0,
      delayMs: () => 300,
      shouldRetry: (error) =>
        isLatest() && error instanceof BundleFetchError && error.status >= 500,
    });

    const source = await readBundleSource(res);

    // Lazy-load the sandbox so its top-level references to browser globals
    // (Document/Window/Navigator/etc. in sandbox/distortions-*.ts) don't end
    // up in the static-viz bundle, which is evaluated by GraalVM and has no
    // DOM constructors.
    const { createPluginSandbox } = await import("./sandbox");
    const sandbox = await createPluginSandbox(plugin.id, sandboxMode);
    const factory = sandbox.evaluate(source);

    if (typeof factory !== "function") {
      throw new Error(
        t`Plugin bundle must have a default export that is a factory function`,
      );
    }

    const props: CreateCustomVisualizationProps<Record<string, unknown>> = {
      defineSetting(definition) {
        // Unjustified type cast. FIXME
        return definition as unknown as CustomVisualizationSettingDefinition<
          Record<string, unknown>
        >;
      },
      locale:
        window.MetabaseUserLocalization?.headers?.language ??
        window.MetabaseSiteLocalization?.headers?.language ??
        "en",
    };

    const vizDef = factory(props);

    if (!isValidVizDefinition(vizDef)) {
      throw new Error(
        t`Plugin factory must return an object with a mount function`,
      );
    }

    // Build a Metabase-compatible identifier, prefixed to avoid collisions
    const identifier = getCustomPluginIdentifier(plugin);
    const prefix = getCustomVizSettingKeyPrefix(identifier);

    const Wrapper = createCustomVizWrapper(
      vizDef.mount,
      vizDef.VisualizationComponent,
      plugin,
      prefix,
    );

    // core app resolves these to a plain same-origin url like
    // `/api/ee/custom-viz-plugin/1/asset?path=icon.svg`, the SDK to an inline
    // `blob:` url to avoid the cross-origin auth issue (see the slot).
    const resolvedIconUrl = await PLUGIN_CUSTOM_VIZ.resolveCustomVizAssetUrl(
      plugin.id,
      plugin.icon,
    );

    // Attach the required static properties onto the component function
    const Component = applyDefaultVisualizationProps(
      ExplicitSize<VisualizationProps>({ wrapped: true })(Wrapper),
      vizDef,
      {
        identifier,
        plugin,
        prefix,
        iconUrl: resolvedIconUrl,
        isDev: Boolean(plugin.dev_bundle_url),
      },
    );

    if (!isLatest()) {
      return identifier;
    }

    // Use registerVisualization for first load; overwrite directly for updates
    // (registerVisualization throws on duplicate identifiers).
    // Check visualizations map directly (not loadedPlugins) because HMR may
    // reset loadedPlugins while the visualizations map retains registrations.
    if (visualizations.has(identifier)) {
      visualizations.set(identifier, Component);
    } else {
      registerVisualization(Component);
    }
    loadedPlugins.set(plugin.id, {
      identifier,
      hash: currentHash,
    });
    loadAppliedSeqByPluginId.set(plugin.id, loadSeq);
    failedPluginHashes.delete(plugin.id);

    return identifier;
  } catch (error) {
    // Suppress the failure if a newer load has superseded this one
    const superseded =
      (loadAppliedSeqByPluginId.get(plugin.id) ?? 0) > loadSeq ||
      (loadStartedSeqByPluginId.get(plugin.id) ?? 0) > loadSeq;
    if (superseded) {
      return null;
    }
    console.error(t`Failed to load plugin "${plugin.display_name}":`, error);
    if (!failedPluginHashes.has(plugin.id)) {
      reportUnavailableCustomVizPlugin(plugin, onMessage);
    }
    failedPluginHashes.set(plugin.id, currentHash);
    return null;
  }
}

/**
 * A guest embed gets the bundle wrapped in JSON, so that its public URL can't be
 * loaded as a script by any page.
 */
async function readBundleSource(response: Response): Promise<string> {
  const isJson = response.headers
    .get("content-type")
    ?.startsWith("application/json");
  if (!isJson) {
    return response.text();
  }

  const body: unknown = await response.json();
  if (!isObject(body) || typeof body.source !== "string") {
    throw new Error("Unexpected custom visualization bundle response");
  }
  return body.source;
}

/**
 * Imperatively load (and register) the plugin backing a `custom:*` display,
 * if it is installed and enabled. Never rejects.
 */
export async function loadCustomVizPluginForDisplay(
  dispatch: DispatchFn,
  display: string,
  {
    sandboxMode,
    onMessage,
    guestToken,
  }: {
    sandboxMode?: SandboxMode;
    onMessage?: (toast: ToastArgs) => void;
    guestToken?: EntityToken | null;
  } = {},
): Promise<LoadCustomVizPluginForDisplayResult> {
  if (!isCustomVizDisplay(display)) {
    return { status: "unavailable" };
  }

  const action = dispatch(
    customVizPluginApi.endpoints.listCustomVizPlugins.initiate(
      guestToken ?? undefined,
    ),
  );

  try {
    const plugins = await action.unwrap();
    const plugin = plugins.find(
      (plugin) => getCustomPluginIdentifier(plugin) === display,
    );

    if (!plugin) {
      onMessage?.({
        variant: "warning",
        message: guestToken
          ? t`Custom visualization "${display}" isn't available in this guest embed.`
          : t`Custom visualization "${display}" was requested but no matching installed plugin was found. Check the name and that the plugin is uploaded.`,
      });
      return { status: "unavailable" };
    }

    const loadedDisplay = await loadCustomVizPlugin(plugin, {
      onMessage,
      sandboxMode,
    });
    return loadedDisplay
      ? { status: "loaded", display: loadedDisplay }
      : { status: "unavailable" };
  } catch (error) {
    console.error(
      t`Failed to look up the plugin for custom visualization "${display}":`,
      error,
    );
    return { status: "error" };
  } finally {
    action.unsubscribe();
  }
}

export const useCustomVizPluginsIcon = () => {
  const { plugins, isLoading } = useCustomVizPlugins();

  return useCallback(
    (
      display: VisualizationDisplay,
    ): { icon: IconData | undefined; isLoading: boolean } => {
      if (isLoading) {
        return { icon: undefined, isLoading: true };
      }
      const currentPlugin = plugins?.find(
        (plugin) => getCustomPluginIdentifier(plugin) === display,
      );
      const icon: IconData | undefined = currentPlugin
        ? {
            name: "unknown",
            iconUrl: getPluginAssetUrl(currentPlugin.id, currentPlugin.icon),
          }
        : undefined;

      return { icon, isLoading: false };
    },
    [plugins, isLoading],
  );
};

type GenericVizDefinition = CustomVisualization<Record<string, unknown>>;
type GenericVizMount = GenericVizDefinition["mount"];
type GenericVizPluginProps = CustomVisualizationProps<Record<string, unknown>>;

function isValidVizDefinition(value: unknown): value is GenericVizDefinition {
  return isObject(value) && typeof value.mount === "function";
}

function createCustomVizWrapper(
  mount: GenericVizMount,
  VisualizationComponent: GenericVizDefinition["VisualizationComponent"],
  plugin: CustomVizPluginRuntime,
  prefix: string,
) {
  return function CustomVizWrapper({
    width,
    height,
    series,
    settings,
    fontFamily,
    onVisualizationClick,
    onHoverChange,
    style,
  }: VisualizationProps & { style?: CSSProperties }) {
    const browserRenderingContext = useBrowserRenderingContext({ fontFamily });

    const renderingContext = useMemo<GenericVizPluginProps["renderingContext"]>(
      () => ({
        getColor: browserRenderingContext.getColor,
        measureText: (text, style) =>
          measureText(text, {
            ...style,
            family: style.family ?? browserRenderingContext.fontFamily,
          }),
        fontFamily: browserRenderingContext.fontFamily,
        colorScheme: browserRenderingContext.colorScheme ?? "light",
      }),
      [browserRenderingContext],
    );

    const handleClick = (clickObject: PluginClickObject | null) =>
      onVisualizationClick(
        clickObject && toHostClickObject(clickObject, settings),
      );

    const handleHover = (hoverObject?: PluginHoverObject | null) =>
      onHoverChange(
        hoverObject ? toHostHoverObject(hoverObject, settings) : hoverObject,
      );

    const pluginProps: GenericVizPluginProps = {
      width,
      height,
      series: toPluginSeries(series, prefix),
      settings: toPluginSettings(settings, prefix),
      renderingContext,
      onClick: handleClick,
      onHover: handleHover,
    };

    const containerRef = usePluginMount<GenericVizPluginProps>(
      (container, props) => mount(VisualizationComponent, container, props),
      pluginProps,
      plugin,
    );

    return (
      <div
        ref={containerRef}
        style={{
          ...style,
          width: style?.width ?? "100%",
          height: style?.height ?? "100%",
        }}
      />
    );
  };
}

export { getCustomPluginIdentifier, getPluginAssetUrl };
