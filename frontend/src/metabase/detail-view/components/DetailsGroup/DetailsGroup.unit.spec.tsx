import fetchMock from "fetch-mock";
import { useState } from "react";

import { setupFieldEndpoints } from "__support__/server-mocks";
import {
  act,
  fireEvent,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { defer } from "metabase/utils/promise";
import type { Field } from "metabase-types/api";
import { createMockColumn, createMockField } from "metabase-types/api/mocks";

import { DetailsGroup } from "./DetailsGroup";

it("does not use another column's foreign key link when the columns reorder", async () => {
  const productsTarget = createMockField({ id: 20, table_id: 5 });
  const peopleTarget = createMockField({ id: 21, table_id: 6 });
  const product = createMockColumn({
    name: "PRODUCT_ID",
    display_name: "Product",
    semantic_type: "type/FK",
    fk_target_field_id: productsTarget.id,
  });
  const person = createMockColumn({
    name: "PERSON_ID",
    display_name: "Person",
    semantic_type: "type/FK",
    fk_target_field_id: peopleTarget.id,
  });
  setupFieldEndpoints(productsTarget);
  const pendingPeopleTarget = defer<Field>();
  fetchMock.get(
    `path:/api/field/${peopleTarget.id}`,
    () => pendingPeopleTarget.promise,
  );

  function Harness() {
    const [reordered, setReordered] = useState(false);
    return (
      <>
        <button onClick={() => setReordered(true)}>Reorder details</button>
        <DetailsGroup
          columns={reordered ? [product, person] : [person, product]}
          row={reordered ? [42, 99] : [99, 42]}
        />
      </>
    );
  }

  renderWithProviders(<Harness />, { withRouter: true });
  try {
    const productLink = await screen.findByRole("link", { name: "42" });
    expect(productLink).toHaveAttribute("href", "/table/5/detail/42");
    productLink.focus();
    fireEvent.click(screen.getByRole("button", { name: "Reorder details" }));
    const [productRow, personRow] = screen.getAllByTestId("object-details-row");
    expect(within(personRow).getByText("Person")).toBeVisible();
    expect(within(personRow).queryByRole("link")).not.toBeInTheDocument();
    const reorderedProductLink = within(productRow).getByRole("link", {
      name: "42",
    });
    expect(reorderedProductLink).toHaveAttribute("href", "/table/5/detail/42");
    expect(reorderedProductLink).toHaveFocus();
  } finally {
    await act(async () => {
      pendingPeopleTarget.resolve(peopleTarget);
      await fetchMock.callHistory.flush(true);
    });
  }
  expect(await screen.findByRole("link", { name: "99" })).toHaveAttribute(
    "href",
    "/table/6/detail/99",
  );
});
