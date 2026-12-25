import { act, renderWithProviders, screen } from "__support__/ui";
import {
  Outlet,
  Route,
  navigate,
  useLocation,
  useRouteLeaveBlocker,
} from "metabase/router";

// Blocks every navigation, scoped to the route it is rendered on, exactly as the
// leave-confirm modals do (guard on a parent layout route).
function Guard() {
  useRouteLeaveBlocker(() => true);
  return null;
}

function Layout() {
  const { pathname } = useLocation();
  return (
    <div>
      <span data-testid="location">{pathname}</span>
      <Guard />
      <Outlet />
    </div>
  );
}

const tree = (
  <Route path="/">
    <Route path="section" element={<Layout />}>
      <Route path="a" element={<span data-testid="a">a</span>} />
      <Route path="b" element={<span data-testid="b">b</span>} />
    </Route>
    <Route path="other" element={<span data-testid="other">other</span>} />
  </Route>
);

// A leave hook is scoped to the route it is registered on: it fires only when a
// navigation leaves that route's subtree. So moving between sibling child routes
// under the guarded layout is allowed, and only leaving the layout is blocked.
describe("route-scoped leave hook", () => {
  it("allows navigation that stays within the guarded route", async () => {
    renderWithProviders(tree, {
      withRouter: true,
      initialRoute: "/section/a",
    });
    expect(await screen.findByTestId("a")).toBeInTheDocument();

    act(() => {
      navigate("/section/b");
    });

    expect(await screen.findByTestId("b")).toBeInTheDocument();
    expect(screen.getByTestId("location")).toHaveTextContent("/section/b");
  });

  it("blocks navigation that leaves the guarded route", async () => {
    renderWithProviders(tree, {
      withRouter: true,
      initialRoute: "/section/a",
    });
    expect(await screen.findByTestId("a")).toBeInTheDocument();

    act(() => {
      navigate("/other");
    });

    await new Promise((resolve) => setTimeout(resolve, 30));
    expect(screen.queryByTestId("other")).not.toBeInTheDocument();
    expect(screen.getByTestId("location")).toHaveTextContent("/section/a");
  });
});

function OwnRouteLayout() {
  const { pathname } = useLocation();
  const blocker = useRouteLeaveBlocker(() => true, {
    checksOwnRoute: () => true,
  });
  return (
    <div>
      <span data-testid="location">{pathname}</span>
      <span data-testid="blocker">{blocker.state}</span>
      <Outlet />
    </div>
  );
}

describe("route-scoped leave hook that checks its own route", () => {
  it("holds navigation that stays within the guarded route", async () => {
    renderWithProviders(
      <Route path="/">
        <Route path="section" element={<OwnRouteLayout />}>
          <Route path="a" element={<span data-testid="a">a</span>} />
          <Route path="b" element={<span data-testid="b">b</span>} />
        </Route>
      </Route>,
      { withRouter: true, initialRoute: "/section/a" },
    );
    expect(await screen.findByTestId("a")).toBeInTheDocument();

    act(() => {
      navigate("/section/b");
    });

    expect(await screen.findByTestId("blocker")).toHaveTextContent("blocked");
    expect(screen.getByTestId("location")).toHaveTextContent("/section/a");
  });
});
