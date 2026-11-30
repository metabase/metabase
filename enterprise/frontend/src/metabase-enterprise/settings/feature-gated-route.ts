import type { ComponentType } from "react";
import { createElement } from "react";

// Not the barrel: through the diagnostic modal and the whitelabel selectors
// it closes an import cycle back onto the plugin slots this module helps
// build.
import { NotFound } from "metabase/common/components/ErrorPages/NotFound";
import { useHasTokenFeature } from "metabase/common/hooks/use-has-token-feature/use-has-token-feature";
import { notFoundRoute } from "metabase/plugins/components/PluginPlaceholder";
import type { PluginRoute } from "metabase/plugins/types";
import type { TokenFeature } from "metabase-types/api";

import { hasPremiumFeature } from "./index";

/**
 * A lazy route whose page follows a premium feature, carrying both branches so
 * tooling can reach the pages without deciding the feature.
 */
export interface FeatureGatedRoute extends PluginRoute {
  gatedOn: TokenFeature;
  enabled: PluginRoute;
  disabled: PluginRoute;
}

type Branch = "enabled" | "disabled";

type BranchState =
  | { status: "loading"; promise: Promise<void> }
  | { status: "ready"; Component: ComponentType }
  | { status: "failed"; error: unknown };

/**
 * A lazy route that picks its page by a premium feature.
 *
 * The router resolves a route's `lazy` once per session, so the resolved
 * component makes the choice, not the loader: it subscribes to the feature and
 * follows it, which keeps a URL visited before a settings refresh consistent
 * with one visited after.
 *
 * The page the current state picks loads before the navigation commits, which
 * keeps `lazy`'s contract of not committing to a blank frame. The other page
 * is only fetched when the feature changes under an open session, and the
 * component suspends while it arrives, so the route's loading fallback shows.
 *
 * A failed load is dropped for the loader, so the router's chunk retries ask
 * for the chunk again. A load that fails after a feature change is thrown to
 * the route's error boundary and stays failed until the page reloads:
 * dropping it from render would make React's re-render a fetch loop.
 *
 * Routes must mount unconditionally; a gate like this is how one of them
 * depends on a feature.
 */
export function featureGatedRoute(
  feature: TokenFeature,
  enabled: PluginRoute,
  disabled: PluginRoute = notFoundRoute,
): FeatureGatedRoute {
  const loaders: Record<Branch, PluginRoute> = { enabled, disabled };
  const states: Partial<Record<Branch, BranchState>> = {};

  const load = (branch: Branch): Promise<void> => {
    const current = states[branch];
    if (current?.status === "loading") {
      return current.promise;
    }
    if (current?.status === "ready") {
      return Promise.resolve();
    }

    const promise = loaders[branch]().then(
      ({ Component }) => {
        states[branch] = { status: "ready", Component };
      },
      (error: unknown) => {
        states[branch] = { status: "failed", error };
        throw error;
      },
    );
    states[branch] = { status: "loading", promise };
    return promise;
  };

  function FeatureGated() {
    const branch: Branch = useHasTokenFeature(feature) ? "enabled" : "disabled";
    const state = states[branch];

    if (state?.status === "ready") {
      return createElement(state.Component);
    }
    if (state?.status === "failed") {
      throw state.error;
    }
    throw load(branch);
  }

  const route = async () => {
    await load(hasPremiumFeature(feature) ? "enabled" : "disabled");
    return { Component: FeatureGated };
  };

  return Object.assign(route, { gatedOn: feature, enabled, disabled });
}

/**
 * `featureGatedRoute` with the feature and the off page bound, for a section
 * whose pages all follow one feature.
 *
 * Gating the children of a gated layout keeps the router from downloading the
 * licensed pages under an upsell, because it resolves every matched route's
 * `lazy`, rendered or not. A loader gets the same gate each time, so routes
 * that share a page also share its component and do not remount it.
 */
export function featureGate(
  feature: TokenFeature,
  disabled?: PluginRoute,
): (enabled: PluginRoute) => FeatureGatedRoute {
  const gates = new WeakMap<PluginRoute, FeatureGatedRoute>();

  return (enabled) => {
    const existing = gates.get(enabled);
    if (existing) {
      return existing;
    }
    const gate = featureGatedRoute(feature, enabled, disabled);
    gates.set(enabled, gate);
    return gate;
  };
}

/**
 * A component that follows a premium feature, for route leaves that hold their
 * component eagerly, such as modal routes and guard wrappers. Without the
 * feature it renders `Disabled`: by default the page an unknown URL gets, and
 * at some sites an `Outlet` or a modal placeholder instead.
 */
export function featureGatedComponent<Props extends object>(
  feature: TokenFeature,
  Enabled: ComponentType<Props>,
  Disabled: ComponentType = NotFound,
): ComponentType<Props> {
  return function FeatureGated(props: Props) {
    return useHasTokenFeature(feature)
      ? createElement(Enabled, props)
      : createElement(Disabled);
  };
}
