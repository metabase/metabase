import fetchMock from "fetch-mock";

import { setupCardParameterRemappingEndpoint } from "__support__/server-mocks";
import { act, renderWithProviders, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import type { FieldValue } from "metabase-types/api";
import { createMockParameter } from "metabase-types/api/mocks";

import { Value } from "./Value";

it("does not show a remapped label from a previous card with the same raw value", async () => {
  const rawValue = "42";
  const parameter = createMockParameter({
    type: "string/=",
    values_source_type: "static-list",
    values_source_config: { values: [[rawValue, "Static label"]] },
  });
  const staleRemapping = defer<FieldValue>();
  const staleRequestStarted = defer<void>();
  const staleRoute = `path:/api/card/1/params/${parameter.id}/remapping`;
  fetchMock.get(staleRoute, () => {
    staleRequestStarted.resolve();
    return staleRemapping.promise;
  });
  setupCardParameterRemappingEndpoint({
    cardId: 2,
    parameterId: parameter.id,
    remappings: [[rawValue, "Current label"]],
  });

  const { rerender } = renderWithProviders(
    <Value remap value={rawValue} parameter={parameter} cardId={1} />,
  );
  try {
    await act(async () => staleRequestStarted.promise);
    rerender(<Value remap value={rawValue} parameter={parameter} cardId={2} />);
    expect(await screen.findByText("Current label")).toBeVisible();
  } finally {
    await act(async () => {
      staleRemapping.resolve([rawValue, "Stale label"]);
      await fetchMock.callHistory.flush(true);
    });
  }

  expect(screen.getByText("Current label")).toBeVisible();
  expect(screen.queryByText("Stale label")).not.toBeInTheDocument();
});
