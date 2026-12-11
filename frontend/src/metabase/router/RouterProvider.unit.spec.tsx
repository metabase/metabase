import { usePrevious } from "react-use";

import { act, renderWithProviders, screen } from "__support__/ui";
import { Route, useLocation, useParams } from "metabase/router";

import { RouterProviderMemory } from "./RouterProvider";

// Mirrors the document /new -> /new leave prompt: a page that derives transient
// state from `usePrevious(location.key)` and expects to stay rendered until the
// user acts on it. It only holds if a same-path navigation re-renders the page
// exactly once, the way v3 `component` routes did.
const LeavePrompt = () => {
  const location = useLocation();
  const previousKey = usePrevious(location.key);
  const navigatedInPlace =
    previousKey !== undefined && location.key !== previousKey;
  return <div>{navigatedInPlace ? "leave-prompt" : "no-prompt"}</div>;
};

const Page = () => {
  const { id } = useParams();
  return <LeavePrompt key={id} />;
};

describe("router/RouterProvider context stability", () => {
  it("keeps a page's usePrevious(location.key) state after a same-path navigation", async () => {
    const { router } = renderWithProviders(
      <Route path="doc/:id" element={<Page />} />,
      { withRouter: true, initialRoute: "/doc/new" },
    );

    expect(await screen.findByText("no-prompt")).toBeInTheDocument();

    act(() => {
      router?.navigate("/doc/new");
    });

    // The context value is memoized, so v3's post-navigation re-render (with an
    // unchanged location) does not re-propagate and wipe the transient state.
    expect(await screen.findByText("leave-prompt")).toBeInTheDocument();
    expect(screen.getByText("leave-prompt")).toBeInTheDocument();
  });
});

describe("router/RouterProvider addresses that no route matches", () => {
  type SetupOpts = {
    initialRoute: string;
  };

  const BrokenPage = () => {
    throw new Error("The orders page failed");
  };

  function setup({ initialRoute }: SetupOpts) {
    renderWithProviders(
      <RouterProviderMemory
        routes={[
          { path: "/orders", element: <BrokenPage /> },
          { path: "/*", element: <div>catch-all page</div> },
        ]}
        initialRoute={initialRoute}
        notFoundFallback={<div>not found page</div>}
      />,
    );
  }

  it("leaves an address without a line break to the catch-all route", async () => {
    setup({ initialRoute: "/no-such-page/x" });

    expect(await screen.findByText("catch-all page")).toBeInTheDocument();
  });

  // The router's pattern for the rest of a path does not match a line break, so no route matches these.
  it.each(["%0A", "%0D", "%E2%80%A8", "%E2%80%A9"])(
    "shows the not found fallback for an address with the encoded line break %s",
    async (lineBreak) => {
      setup({ initialRoute: `/no-such-page/x${lineBreak}y` });

      expect(await screen.findByText("not found page")).toBeInTheDocument();
    },
  );

  it("leaves an error that a page throws to the router's own screen", async () => {
    jest.spyOn(console, "error").mockImplementation(() => undefined);
    setup({ initialRoute: "/orders" });

    expect(
      await screen.findByText("Unexpected Application Error!"),
    ).toBeInTheDocument();
    expect(screen.getByText("The orders page failed")).toBeInTheDocument();
    expect(screen.queryByText("not found page")).not.toBeInTheDocument();
  });
});
