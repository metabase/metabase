import userEvent from "@testing-library/user-event";

import { act, screen, waitFor } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";

import {
  setup as baseSetup,
  ossRoutes,
  premiumRoutes,
  routeObjtoArray,
  upsellRoutes,
} from "./setup";

const setup = async ({ isAdmin = true, initialRoute = "" } = {}) => {
  return baseSetup({
    enterprisePlugins: undefined,
    hasTokenFeatures: false,
    isAdmin,
    initialRoute,
  });
};

const routes = routeObjtoArray(ossRoutes);
const notFoundRoutes = routeObjtoArray(premiumRoutes);
const upsells = routeObjtoArray(upsellRoutes);

describe("Admin Settings Routing - OSS", () => {
  it("renders the settings editor", async () => {
    await setup({ isAdmin: true });
    expect(
      await screen.findByTestId("admin-layout-content"),
    ).toBeInTheDocument();
  });

  it("returns to the previous page when navigating back from the admin settings (metabase#21532)", async () => {
    const { router: maybeRouter } = await baseSetup({
      enterprisePlugins: undefined,
      isAdmin: true,
      withAdminApp: true,
    });
    const router = checkNotNull(maybeRouter);

    await userEvent.click(await screen.findByTestId("app-switcher-target"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Admin/ }),
    );

    expect(
      await screen.findByTestId("admin-layout-content"),
    ).toBeInTheDocument();
    expect(router.location.pathname).toBe("/admin/settings/general");

    act(() => {
      router.back();
    });

    await waitFor(() => expect(router.location.pathname).toBe("/"));
    expect(
      screen.queryByTestId("admin-layout-content"),
    ).not.toBeInTheDocument();
    expect(screen.getByTestId("app-switcher-target")).toBeInTheDocument();
  });

  describe("renders the OSS routes", () => {
    it.each(routes)(
      "renders the $name route",
      async ({ path, testPattern }) => {
        await setup({ isAdmin: true, initialRoute: path });
        expect(await screen.findByText(testPattern)).toBeInTheDocument();
      },
    );
  });

  it("redirects old remote-sync route to git-sync route", async () => {
    const { router: maybeRouter } = await setup({
      isAdmin: true,
      initialRoute: "/remote-sync",
    });
    const router = checkNotNull(maybeRouter);

    expect(
      await screen.findByText(/Manage your Metabase content in Git/i),
    ).toBeInTheDocument();
    expect(router.location.pathname).toBe("/admin/settings/git-sync");
  });

  describe("should show an upsell on the $name route", () => {
    it.each(upsells)(
      "should show an upsell on the $name route",
      async ({ path }) => {
        await setup({ isAdmin: true, initialRoute: path });
        expect(
          await screen.findByText("Make Metabase look like you"),
        ).toBeInTheDocument();
      },
    );
  });

  describe("does not render the premium routes", () => {
    it("does not show the enterprise version of the license route", async () => {
      await setup({ isAdmin: true, initialRoute: "/license" });
      expect(
        await screen.findByText("Explore our paid plans"),
      ).toBeInTheDocument();
      expect(screen.queryByText(/Billing/)).not.toBeInTheDocument();
    });

    it("shows the authentication page on the user provisioning route", async () => {
      await setup({
        isAdmin: true,
        initialRoute: "/authentication/user-provisioning",
      });
      expect(
        await screen.findByText(/Sign in with Google/i),
      ).toBeInTheDocument();
      expect(screen.queryByText("User provisioning")).not.toBeInTheDocument();
    });

    it.each(notFoundRoutes)(
      "should not find the $name enterprise route",
      async ({ path, testPattern }) => {
        await setup({ isAdmin: true, initialRoute: path });
        expect(screen.queryByText(testPattern)).not.toBeInTheDocument();
      },
    );
  });
});
