import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useState } from "react";

import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { createEmptyTenantDraft } from "metabase/embedding/setup-guide/components/SetupPermissionsAndTenantsPage/utils";
import type { CreatedTenantData } from "metabase/plugins/oss/tenants";

import { CreateTenantsOnboardingStep } from "./CreateTenantsOnboardingStep";

function TenantEditor({
  onCreated,
}: {
  onCreated: (tenants: CreatedTenantData[]) => void;
}) {
  const [tenants, setTenants] = useState(() =>
    [1, 2, 3].map((index) => ({
      ...createEmptyTenantDraft(index),
      dataIsolationFieldValue: `db-${index}`,
    })),
  );
  return (
    <CreateTenantsOnboardingStep
      tenants={tenants}
      onTenantsChange={setTenants}
      onTenantsCreated={onCreated}
      strategy="database-routing"
    />
  );
}

it("assigns a free default slug after deleting an earlier draft", async () => {
  renderWithProviders(
    <TenantEditor onCreated={jest.fn<void, [CreatedTenantData[]]>()} />,
  );

  const [remove] = screen.getAllByRole("button", { name: "Remove tenant" });
  await userEvent.click(remove);
  await userEvent.click(screen.getByRole("button", { name: /New tenant/ }));

  expect(
    screen
      .getAllByLabelText("Tenant slug")
      .map((input) => (input instanceof HTMLInputElement ? input.value : null)),
  ).toEqual(["tenant-2", "tenant-3", "tenant-4"]);
});

it("removes only the focused tenant and submits the surviving drafts", async () => {
  const endpoint = "path:/api/ee/tenant";
  fetchMock.post(endpoint, 204);
  const onCreated = jest.fn<void, [CreatedTenantData[]]>();
  renderWithProviders(<TenantEditor onCreated={onCreated} />);

  const [remove] = screen.getAllByRole("button", { name: "Remove tenant" });
  remove.focus();
  await userEvent.keyboard("{Enter}{Enter}");

  expect(screen.queryByDisplayValue("Tenant 1")).not.toBeInTheDocument();
  expect(screen.getByDisplayValue("Tenant 2")).toBeInTheDocument();
  expect(screen.getByDisplayValue("Tenant 3")).toBeInTheDocument();
  await userEvent.click(screen.getByRole("button", { name: "Create tenants" }));
  await waitFor(() => expect(onCreated).toHaveBeenCalledTimes(1));

  expect(onCreated).toHaveBeenCalledWith([
    { name: "Tenant 2", slug: "tenant-2", dataIsolationFieldValue: "db-2" },
    { name: "Tenant 3", slug: "tenant-3", dataIsolationFieldValue: "db-3" },
  ]);
  const payloads: unknown[] = await Promise.all(
    fetchMock.callHistory.calls(endpoint).map((call) => call.request?.json()),
  );
  expect(payloads).toEqual([
    {
      name: "Tenant 2",
      slug: "tenant-2",
      attributes: { database_slug: "db-2" },
    },
    {
      name: "Tenant 3",
      slug: "tenant-3",
      attributes: { database_slug: "db-3" },
    },
  ]);
});
