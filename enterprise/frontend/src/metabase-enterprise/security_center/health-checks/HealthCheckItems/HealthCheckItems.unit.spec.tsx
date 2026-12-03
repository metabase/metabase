import { useEffect, useState } from "react";

import { act, renderWithProviders, screen } from "__support__/ui";
import * as Urls from "metabase/urls";
import { defer } from "metabase/utils/promise";
import type { HealthCheckItem } from "metabase-types/api";
import {
  createMockHealthCheck,
  createMockHealthCheckItem,
} from "metabase-types/api/mocks/security-center";

import { HealthCheckItems } from "./HealthCheckItems";

const FIRST = createMockHealthCheckItem({
  status: "fail",
  entity_type: "database",
  entity_id: 1,
  entity_name: "Orders",
});
const SECOND = createMockHealthCheckItem({
  status: "fail",
  entity_type: "database",
  entity_id: 2,
  entity_name: "Inventory",
});

function RefreshingChecks({
  refresh,
}: {
  refresh: Promise<HealthCheckItem[]>;
}) {
  const [items, setItems] = useState([FIRST, SECOND]);
  useEffect(() => {
    void refresh.then(setItems);
  }, [refresh]);
  return (
    <HealthCheckItems
      check={createMockHealthCheck({ id: "all-users-permissions", items })}
    />
  );
}

it("does not retarget a focused permissions link when health results reorder", async () => {
  const refresh = defer<HealthCheckItem[]>();
  renderWithProviders(<RefreshingChecks refresh={refresh.promise} />, {
    withRouter: true,
  });
  const [ordersLink] = screen.getAllByRole("link", {
    name: "Open permissions",
  });
  ordersLink.focus();
  expect(ordersLink).toHaveAttribute("href", Urls.databaseDataPermissions(1));

  await act(async () => refresh.resolve([SECOND, FIRST]));

  const [firstLink, secondLink] = screen.getAllByRole("link", {
    name: "Open permissions",
  });
  expect(firstLink).toHaveAttribute("href", Urls.databaseDataPermissions(2));
  expect(secondLink).toHaveAttribute("href", Urls.databaseDataPermissions(1));
  expect(secondLink).toHaveFocus();
});
