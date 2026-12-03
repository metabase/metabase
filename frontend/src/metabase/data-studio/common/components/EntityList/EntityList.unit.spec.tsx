import userEvent from "@testing-library/user-event";

import { render, screen } from "__support__/ui";

import { EntityList } from "./EntityList";

it("keeps the focused entity when a new entity is inserted before it", async () => {
  const first = { id: 1, name: "Revenue" };
  const second = { id: 2, name: "Customers" };
  const openEntity = jest.fn<void, [number]>();
  const renderList = (items: (typeof first)[]) => (
    <EntityList
      items={items}
      title="Measures"
      emptyState={{
        icon: "empty",
        title: "No measures",
        message: "Create a measure",
      }}
      renderItem={(item) => (
        <button key={item.id} onClick={() => openEntity(item.id)}>
          {item.name}
        </button>
      )}
    />
  );
  const { rerender } = render(renderList([second]));
  await userEvent.tab();
  expect(screen.getByRole("button", { name: "Customers" })).toHaveFocus();

  rerender(renderList([first, second]));
  expect(screen.getByRole("button", { name: "Customers" })).toHaveFocus();
  await userEvent.keyboard("{Enter}");
  expect(openEntity).toHaveBeenCalledWith(second.id);
});
