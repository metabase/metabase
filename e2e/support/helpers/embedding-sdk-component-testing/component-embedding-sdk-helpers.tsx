import {
  MetabaseProvider,
  type MetabaseProviderProps,
} from "@metabase/embedding-sdk-react";
import type { JSX } from "react";
import React from "react";

import { METABASE_INSTANCE_URL } from "e2e/support/helpers";
import { deleteConflictingCljsGlobals } from "metabase/embedding-sdk/test/delete-conflicting-cljs-globals";
import type { DeepPartial } from "metabase/embedding-sdk/types/utils";

export const DEFAULT_SDK_AUTH_PROVIDER_CONFIG = {
  metabaseInstanceUrl: METABASE_INSTANCE_URL,
};

export interface MountSdkOptions {
  strictMode?: boolean;
}

export function mountSdk(
  children: JSX.Element,
  { strictMode = false }: MountSdkOptions = {},
) {
  return strictMode
    ? cy.mount(<React.StrictMode>{children}</React.StrictMode>)
    : cy.mount(children);
}

export interface MountSdkContentOptions extends MountSdkOptions {
  sdkProviderProps?: DeepPartial<MetabaseProviderProps>;
  waitForUser?: boolean;
}

export function mountSdkContent(
  children: JSX.Element,
  {
    sdkProviderProps,
    strictMode = false,
    waitForUser = true,
  }: MountSdkContentOptions = {},
) {
  const isGuest = !!sdkProviderProps?.authConfig?.isGuest;

  if (!isGuest) {
    cy.intercept("GET", "/api/user/current").as("getUser");
  }

  const reactNode = (
    <div style={{ height: 800 }}>
      <MetabaseProvider
        {...sdkProviderProps}
        authConfig={{
          ...DEFAULT_SDK_AUTH_PROVIDER_CONFIG,
          ...sdkProviderProps?.authConfig,
        }}
      >
        {children}
      </MetabaseProvider>
    </div>
  );

  if (strictMode) {
    cy.mount(<React.StrictMode>{reactNode}</React.StrictMode>);
  } else {
    cy.mount(reactNode);
  }

  if (!isGuest && waitForUser) {
    // When running stress tests with network throttling, the request can take longer to complete
    // as it first needs to fetch the bundle from the server
    cy.wait("@getUser", { timeout: 20_000 }).then(({ response }) => {
      expect(response?.statusCode).to.equal(200);
    });
  }
}

export function getSdkBundleScriptElement(): HTMLScriptElement | null {
  return document.querySelector('[data-embedding-sdk-bundle="true"]');
}

/** Removes the SDK bundle from the page, so the next test loads it again from scratch */
export function sdkBundleCleanup() {
  getSdkBundleScriptElement()?.remove();
  Reflect.deleteProperty(window, "METABASE_EMBEDDING_SDK_BUNDLE");
  Reflect.deleteProperty(window, "METABASE_PROVIDER_PROPS_STORE");
  Reflect.deleteProperty(window, "METABASE_EMBEDDING_SDK_AUTH_STATE");
  Reflect.deleteProperty(window, "METABASE_EMBEDDING_SDK_ASSET_BASE_URL");
  // The chunked and the monolithic bundle share this chunk registry, so with a stale one
  // the next bundle runs the chunks of the previous one when it starts
  Reflect.deleteProperty(window, "rspackChunkembedding_sdk_bundle");
  deleteConflictingCljsGlobals();
}
