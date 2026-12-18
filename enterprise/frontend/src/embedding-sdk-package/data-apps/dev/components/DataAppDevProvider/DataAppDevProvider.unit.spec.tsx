import { act, render, screen } from "@testing-library/react";

import { ensureMetabaseProviderPropsStore } from "embedding-sdk-shared/lib/ensure-metabase-provider-props-store";
import { hostRealmElementGuard } from "metabase-enterprise/data-apps/sandbox/host-element-guard";

import { DataAppDevProvider } from "./DataAppDevProvider";

jest.mock(
  "embedding-sdk-package/components/public/MetabaseProvider/MetabaseProvider",
  () => ({
    MetabaseProvider: ({ children }: { children: React.ReactNode }) => (
      <>{children}</>
    ),
  }),
);

describe("DataAppDevProvider", () => {
  it("registers the data-app dev context and the runnable actions for the bundle realm, and renders children once the SDK store exists", () => {
    render(
      <DataAppDevProvider
        appSlug="sales"
        runnableActions={["requestDiscount000001"]}
        authConfig={{ metabaseInstanceUrl: "http://localhost:3000" }}
      >
        <div>app content</div>
      </DataAppDevProvider>,
    );

    expect(screen.queryByText("app content")).not.toBeInTheDocument();

    act(() => {
      ensureMetabaseProviderPropsStore().updateInternalProps({
        reduxStore: {},
      });
    });

    expect(screen.getByText("app content")).toBeInTheDocument();
    expect(
      ensureMetabaseProviderPropsStore().getState().internalProps.dataApp,
    ).toEqual({
      name: "sales",
      isDev: true,
      exportIframeGrant: hostRealmElementGuard.withIframeGrant,
      runnableActions: ["requestDiscount000001"],
    });
  });
});
