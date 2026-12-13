import userEvent from "@testing-library/user-event";

import { setupCollectionByIdEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import { createMockCollection } from "metabase-types/api/mocks";

import { CollectionBreadcrumbTrail } from "./CollectionBreadcrumbTrail";
import type { BreadcrumbCrumb } from "./types";

type SetupOpts = {
  path: BreadcrumbCrumb[];
  terminal?: BreadcrumbCrumb;
};

function setup({ path, terminal }: SetupOpts) {
  return renderWithProviders(
    <CollectionBreadcrumbTrail path={path} terminal={terminal} />,
    { withRouter: true },
  );
}

const PATH: BreadcrumbCrumb[] = [
  { kind: "static", key: "first", icon: "collection", label: "First" },
  { kind: "static", key: "middle", icon: "collection", label: "Middle" },
  { kind: "static", key: "last", icon: "collection", label: "Last" },
];

describe("CollectionBreadcrumbTrail", () => {
  it("renders short paths without collapsing them", () => {
    setup({ path: PATH.slice(0, 2) });

    expect(screen.getByText("First")).toBeInTheDocument();
    expect(screen.getByText("Middle")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Expand" }),
    ).not.toBeInTheDocument();
  });

  it("collapses long paths and expands them on click", async () => {
    setup({ path: PATH });

    expect(screen.getByText("First")).toBeInTheDocument();
    expect(screen.getByText("Last")).toBeInTheDocument();
    expect(screen.queryByText("Middle")).not.toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Expand" }));

    expect(screen.getByText("Middle")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Expand" }),
    ).not.toBeInTheDocument();
  });

  it("keeps the terminal crumb visible when the path is collapsed", () => {
    setup({
      path: PATH,
      terminal: {
        kind: "static",
        key: "dashboard",
        icon: "dashboard",
        label: "Dashboard",
        to: "/dashboard/4",
      },
    });

    expect(screen.queryByText("Middle")).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Dashboard" })).toHaveAttribute(
      "href",
      "/dashboard/4",
    );
  });

  it("runs static crumb callbacks", async () => {
    const onClick = jest.fn(() => {});
    setup({
      path: [
        {
          kind: "static",
          key: "all",
          icon: "collection",
          label: "All collections",
          onClick,
        },
      ],
    });

    await userEvent.click(screen.getByText("All collections"));

    expect(onClick).toHaveBeenCalledTimes(1);
  });

  it("runs collection crumb callbacks", async () => {
    const collection = createMockCollection({ id: 3, name: "Sales" });
    const onClick = jest.fn(() => {});
    setupCollectionByIdEndpoint({ collections: [collection] });
    setup({ path: [{ kind: "collection", collection, onClick }] });

    await userEvent.click(await screen.findByText("Sales"));

    expect(onClick).toHaveBeenCalledTimes(1);
  });
});
