import userEvent from "@testing-library/user-event";
import {
  type JSX,
  type PropsWithChildren,
  Suspense,
  useLayoutEffect,
  useState,
  useTransition,
} from "react";

import { act, renderRoutes, renderWithProviders, screen } from "__support__/ui";
import { Navigate, Route, useNavigate } from "metabase/router";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";

import { hasUnsavedChanges } from "./route-leave-guards";
import { useRouteLeaveBlocker } from "./use-route-leave-blocker";

const shouldBlock = jest.fn();

/**
 * Renders the blocker's state, and buttons for the two ways out of it, so a spec
 * can assert on a parked navigation and then resume or drop it.
 */
function Guard() {
  const blocker = useRouteLeaveBlocker(shouldBlock);

  return (
    <div>
      <span data-testid="blocker-state">{blocker.state}</span>
      <span data-testid="blocked-pathname">
        {blocker.location?.pathname ?? ""}
      </span>
      <button onClick={() => blocker.proceed?.()}>proceed</button>
      <button onClick={() => blocker.reset?.()}>reset</button>
    </div>
  );
}

const setup = (initialRoute = "/a") => {
  const { router } = renderWithProviders(
    <Route path="/">
      <Route path="a" element={<Guard />} />
      <Route path="b" element={<span>page b</span>} />
    </Route>,
    { withRouter: true, initialRoute },
  );

  return { router: checkNotNull(router) };
};

describe("useRouteLeaveBlocker", () => {
  beforeEach(() => {
    shouldBlock.mockReturnValue(false);
  });

  it("parks a push while it blocks", () => {
    shouldBlock.mockReturnValue(true);
    const { router } = setup();

    act(() => router.navigate("/b"));

    expect(router.location.pathname).toBe("/a");
    expect(screen.getByTestId("blocker-state")).toHaveTextContent("blocked");
  });

  it("keeps holding navigation while an uncommitted render says the form is clean", async () => {
    const renderingCleanForm = defer<void>();
    const cleanForm = defer<void>();

    function UnsavedForm() {
      const [, startTransition] = useTransition();
      const [isDirty, setIsDirty] = useState(true);
      const blocker = useRouteLeaveBlocker(() => isDirty);

      if (!isDirty) {
        renderingCleanForm.resolve();
        throw cleanForm.promise;
      }

      return (
        <>
          <button onClick={() => startTransition(() => setIsDirty(false))}>
            Prepare saved form
          </button>
          {blocker.state === "blocked" && <p>Keep your unsaved changes?</p>}
        </>
      );
    }

    const { router } = renderWithProviders(
      <Route path="/">
        <Route
          path="a"
          element={
            <Suspense fallback="Loading">
              <UnsavedForm />
            </Suspense>
          }
        />
        <Route path="b" element={<span>page b</span>} />
      </Route>,
      { withRouter: true, initialRoute: "/a" },
    );

    await userEvent.click(
      screen.getByRole("button", { name: "Prepare saved form" }),
    );
    await renderingCleanForm.promise;
    act(() => checkNotNull(router).navigate("/b"));

    expect(checkNotNull(router).location.pathname).toBe("/a");
    expect(screen.getByText("Keep your unsaved changes?")).toBeInTheDocument();
  });

  it("lets a push through when it does not block", () => {
    const { router } = setup();

    act(() => router.navigate("/b"));

    expect(router.location.pathname).toBe("/b");
  });

  it("parks a replace while it blocks", () => {
    shouldBlock.mockReturnValue(true);
    const { router } = setup();

    act(() => router.navigate("/b", { replace: true }));

    expect(router.location.pathname).toBe("/a");
  });

  it("hands the attempted destination and the navigation type to the caller", () => {
    shouldBlock.mockReturnValue(true);
    const { router } = setup();

    act(() => router.navigate("/b?x=1"));

    expect(shouldBlock).toHaveBeenCalledWith(
      expect.objectContaining({
        nextLocation: expect.objectContaining({
          pathname: "/b",
          search: "?x=1",
        }),
        historyAction: "PUSH",
      }),
    );
    expect(screen.getByTestId("blocked-pathname")).toHaveTextContent("/b");
  });

  it("resumes the parked navigation on proceed", async () => {
    shouldBlock.mockReturnValue(true);
    const { router } = setup();
    act(() => router.navigate("/b"));

    await userEvent.click(screen.getByRole("button", { name: "proceed" }));

    expect(router.location.pathname).toBe("/b");
    expect(screen.getByText("page b")).toBeInTheDocument();
  });

  it("drops the parked navigation on reset", async () => {
    shouldBlock.mockReturnValue(true);
    const { router } = setup();
    act(() => router.navigate("/b"));

    await userEvent.click(screen.getByRole("button", { name: "reset" }));

    expect(router.location.pathname).toBe("/a");
    expect(screen.getByTestId("blocker-state")).toHaveTextContent("unblocked");
  });

  it("cancels the browser back button while it blocks", () => {
    const { router } = setup();
    act(() => router.navigate("/b"));
    act(() => router.navigate("/a"));
    shouldBlock.mockReturnValue(true);

    act(() => router.back());

    expect(router.location.pathname).toBe("/a");
  });

  it("lets the browser back button through when it does not block", () => {
    const { router } = setup();
    act(() => router.navigate("/b"));
    act(() => router.navigate("/a"));

    act(() => router.back());

    expect(router.location.pathname).toBe("/b");
  });
});

const outerShouldBlock = jest.fn();

function OuterGuard({ children }: PropsWithChildren) {
  const blocker = useRouteLeaveBlocker(outerShouldBlock);

  return (
    <div>
      <span data-testid="outer-state">{blocker.state}</span>
      <button onClick={() => blocker.proceed?.()}>proceed outer</button>
      {children}
    </div>
  );
}

const setupNestedGuards = () => {
  const { router } = renderWithProviders(
    <Route path="/">
      <Route
        path="a"
        element={
          <OuterGuard>
            <Guard />
          </OuterGuard>
        }
      />
      <Route path="b" element={<span>page b</span>} />
    </Route>,
    { withRouter: true, initialRoute: "/a" },
  );

  return { router: checkNotNull(router) };
};

// react-router holds one blocker per router. The app fans that one out, so a
// guard is not silently dropped when another is mounted on the same page: the
// caching sidebar mounts one inside the dashboard and the query builder, which
// carry their own.
describe("useRouteLeaveBlocker with several guards mounted", () => {
  beforeEach(() => {
    outerShouldBlock.mockReturnValue(false);
    shouldBlock.mockReturnValue(false);
  });

  it("blocks when only the inner guard says so", () => {
    shouldBlock.mockReturnValue(true);
    const { router } = setupNestedGuards();

    act(() => router.navigate("/b"));

    expect(router.location.pathname).toBe("/a");
    expect(screen.getByTestId("blocker-state")).toHaveTextContent("blocked");
    expect(screen.getByTestId("outer-state")).toHaveTextContent("unblocked");
  });

  it("blocks when only the outer guard says so", () => {
    outerShouldBlock.mockReturnValue(true);
    const { router } = setupNestedGuards();

    act(() => router.navigate("/b"));

    expect(router.location.pathname).toBe("/a");
    expect(screen.getByTestId("outer-state")).toHaveTextContent("blocked");
    expect(screen.getByTestId("blocker-state")).toHaveTextContent("unblocked");
  });

  it("gives the prompt to the inner guard when both say so", () => {
    outerShouldBlock.mockReturnValue(true);
    shouldBlock.mockReturnValue(true);
    const { router } = setupNestedGuards();

    act(() => router.navigate("/b"));

    expect(router.location.pathname).toBe("/a");
    expect(screen.getByTestId("blocker-state")).toHaveTextContent("blocked");
    expect(screen.getByTestId("outer-state")).toHaveTextContent("unblocked");
  });

  it("asks the outer guard once the inner one is let through", async () => {
    outerShouldBlock.mockReturnValue(true);
    shouldBlock.mockReturnValue(true);
    const { router } = setupNestedGuards();
    act(() => router.navigate("/b"));

    await userEvent.click(screen.getByRole("button", { name: "proceed" }));

    // Letting the inner guard through hands the prompt to the outer one rather
    // than releasing the navigation, so a second dirty form still gets a say.
    expect(screen.getByTestId("outer-state")).toHaveTextContent("blocked");
    expect(screen.getByTestId("blocker-state")).toHaveTextContent("unblocked");
    expect(router.location.pathname).toBe("/a");
  });

  it("resumes the navigation once every guard has been asked", async () => {
    outerShouldBlock.mockReturnValue(true);
    shouldBlock.mockReturnValue(true);
    const { router } = setupNestedGuards();
    act(() => router.navigate("/b"));

    await userEvent.click(screen.getByRole("button", { name: "proceed" }));
    await userEvent.click(
      screen.getByRole("button", { name: "proceed outer" }),
    );

    expect(await screen.findByText("page b")).toBeInTheDocument();
    expect(router.location.pathname).toBe("/b");
  });

  it("drops the navigation when any guard in the chain resets", async () => {
    outerShouldBlock.mockReturnValue(true);
    shouldBlock.mockReturnValue(true);
    const { router } = setupNestedGuards();
    act(() => router.navigate("/b"));

    await userEvent.click(screen.getByRole("button", { name: "reset" }));

    expect(router.location.pathname).toBe("/a");
    expect(screen.getByTestId("blocker-state")).toHaveTextContent("unblocked");
    expect(screen.getByTestId("outer-state")).toHaveTextContent("unblocked");
  });

  it("lets a navigation through when neither says so", () => {
    const { router } = setupNestedGuards();

    act(() => router.navigate("/b"));

    expect(router.location.pathname).toBe("/b");
  });
});

function RedirectInLayoutEffect() {
  const navigate = useNavigate();
  useLayoutEffect(() => {
    navigate("/c", { replace: true });
  }, [navigate]);
  return null;
}

const setupRedirectingDestination = (destination: JSX.Element) => {
  const { router } = renderWithProviders(
    <Route path="/">
      <Route path="a" element={<Guard />} />
      <Route path="b" element={destination} />
      <Route path="c" element={<span>page c</span>} />
    </Route>,
    { withRouter: true, initialRoute: "/a" },
  );

  return { router: checkNotNull(router) };
};

// metabase#82316: `/admin` redirects on mount, and leaving a dirty page for it
// left a blank screen.
describe("useRouteLeaveBlocker when the destination redirects on mount", () => {
  beforeEach(() => {
    shouldBlock.mockReturnValue(true);
  });

  it("follows a redirect made from a layout effect", async () => {
    const { router } = setupRedirectingDestination(<RedirectInLayoutEffect />);
    act(() => router.navigate("/b"));

    await userEvent.click(screen.getByRole("button", { name: "proceed" }));

    expect(await screen.findByText("page c")).toBeInTheDocument();
    expect(router.location.pathname).toBe("/c");
  });

  it("follows a redirect made from a passive effect", async () => {
    const { router } = setupRedirectingDestination(
      <Navigate to="/c" replace />,
    );
    act(() => router.navigate("/b"));

    await userEvent.click(screen.getByRole("button", { name: "proceed" }));

    expect(await screen.findByText("page c")).toBeInTheDocument();
    expect(router.location.pathname).toBe("/c");
  });
});

// A guard registers with the provider above it, which only a mounted router
// supplies. Without one it registers nowhere, so it cannot hold a navigation it
// has no way to release.
describe("useRouteLeaveBlocker outside a router", () => {
  it("is inert rather than an error", () => {
    shouldBlock.mockReturnValue(true);
    shouldBlock.mockClear();

    renderWithProviders(<Guard />, { withRouter: false });

    expect(screen.getByTestId("blocker-state")).toHaveTextContent("unblocked");
    expect(shouldBlock).not.toHaveBeenCalled();
  });
});

/**
 * Answers for a full page load, which unmounts every page rather than moving
 * between them, so the exemptions a guard applies to a destination inside its
 * own page do not hold for it.
 */
describe("hasUnsavedChanges", () => {
  beforeEach(() => {
    shouldBlock.mockReturnValue(false);
  });

  it("reports what a guard holds, whatever destination it exempts", () => {
    // The shape of `isNavigationAllowed`: dirty, and happy to move inside its
    // own page.
    shouldBlock.mockImplementation(
      ({ nextLocation }) => !nextLocation.pathname.startsWith("/a"),
    );
    setup();

    expect(hasUnsavedChanges()).toBe(true);
  });

  it("reports nothing when no guard holds anything", () => {
    setup();

    expect(hasUnsavedChanges()).toBe(false);
  });

  /**
   * The user was asked about this navigation and chose to leave the work
   * behind, so it is no longer a reason to keep the page. The guard is still
   * mounted while the destination's chunk is on its way, which is where this is
   * asked from.
   */
  it("skips a guard that already let the navigation through", async () => {
    shouldBlock.mockReturnValue(true);
    const { router } = renderRoutes(
      [
        { path: "/a", element: <Guard /> },
        // A chunk that never arrives, so the navigation stays in flight.
        { path: "/b", lazy: () => new Promise<never>(() => {}) },
      ],
      { initialRoute: "/a" },
    );

    act(() => {
      router?.navigate("/b");
    });
    expect(screen.getByTestId("blocker-state")).toHaveTextContent("blocked");
    expect(hasUnsavedChanges()).toBe(true);

    await userEvent.click(screen.getByRole("button", { name: "proceed" }));

    expect(screen.getByTestId("blocker-state")).toBeInTheDocument();
    expect(hasUnsavedChanges()).toBe(false);
  });

  // One slot holds the probe, so the provider that mounted last owns it.
  // Unmounting an older one must not empty it.
  it("keeps answering after an older provider unmounts", () => {
    shouldBlock.mockReturnValue(true);
    const { unmount: unmountOlder } = renderWithProviders(
      <Route path="/">
        <Route path="a" element={<Guard />} />
      </Route>,
      { withRouter: true, initialRoute: "/a" },
    );
    setup();

    unmountOlder();

    expect(hasUnsavedChanges()).toBe(true);
  });
});
