import userEvent from "@testing-library/user-event";
import { useEffect, useState } from "react";

import { act, renderWithProviders, screen } from "__support__/ui";
import * as Urls from "metabase/urls";
import { defer } from "metabase/utils/promise";
import type { DependencyNode } from "metabase-types/api";

import { DependencyList } from "./DependencyList";

const FIRST: DependencyNode = {
  id: 1,
  type: "data-app",
  data: { name: "First app", slug: "first-app" },
};
const SECOND: DependencyNode = {
  id: 2,
  type: "data-app",
  data: { name: "Second app", slug: "second-app" },
};

function ReorderingList({ reorder }: { reorder: Promise<void> }) {
  const [nodes, setNodes] = useState([FIRST, SECOND]);
  useEffect(() => {
    void reorder.then(() => setNodes([SECOND, FIRST]));
  }, [reorder]);
  return <DependencyList nodes={nodes} />;
}

it("keeps the open menu on the original dependency after reordering", async () => {
  const reorder = defer<void>();
  renderWithProviders(<ReorderingList reorder={reorder.promise} />, {
    withRouter: true,
  });
  await userEvent.click(screen.getByLabelText("First app"));
  const name = /View in dependency graph/;
  expect(await screen.findByRole("menuitem", { name })).toHaveAttribute(
    "href",
    Urls.dependencyGraph({ entry: FIRST }),
  );

  await act(async () => reorder.resolve());
  expect(screen.getAllByText(/^(First|Second) app$/)[0]).toHaveTextContent(
    "Second app",
  );

  expect(screen.getByRole("menuitem", { name })).toHaveAttribute(
    "href",
    Urls.dependencyGraph({ entry: FIRST }),
  );
});
