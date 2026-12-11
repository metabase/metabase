import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import type { User } from "metabase-types/api";
import { createMockUser } from "metabase-types/api/mocks";

import { CanAccessSecurityCenter } from "./utils";

const SECURITY_CENTER_PATH = "/admin/security-center/advisories";

const SecurityCenterPage = () => <div>security center</div>;
const Unauthorized = () => <div>unauthorized</div>;

type SetupOpts = {
  user: User;
};

const setup = ({ user }: SetupOpts) =>
  renderWithProviders(
    <>
      <Route element={<CanAccessSecurityCenter />}>
        <Route path={SECURITY_CENTER_PATH} element={<SecurityCenterPage />} />
      </Route>
      <Route path="/unauthorized" element={<Unauthorized />} />
    </>,
    {
      storeInitialState: createMockState({ currentUser: user }),
      withRouter: true,
      initialRoute: SECURITY_CENTER_PATH,
    },
  );

describe("CanAccessSecurityCenter", () => {
  it("lets an admin open Security Center", async () => {
    const { router } = setup({
      user: createMockUser({ is_superuser: true }),
    });

    expect(await screen.findByText("security center")).toBeInTheDocument();
    expect(router?.location.pathname).toBe(SECURITY_CENTER_PATH);
  });

  it("lets a user with the monitoring application permission open Security Center", async () => {
    const { router } = setup({
      user: createMockUser({
        is_superuser: false,
        permissions: { can_access_monitoring: true },
      }),
    });

    expect(await screen.findByText("security center")).toBeInTheDocument();
    expect(router?.location.pathname).toBe(SECURITY_CENTER_PATH);
  });

  it("sends a user without the monitoring application permission to /unauthorized", async () => {
    const { router } = setup({
      user: createMockUser({
        is_superuser: false,
        permissions: { can_access_monitoring: false },
      }),
    });

    expect(await screen.findByText("unauthorized")).toBeInTheDocument();
    expect(router?.location.pathname).toBe("/unauthorized");
    expect(screen.queryByText("security center")).not.toBeInTheDocument();
  });
});
