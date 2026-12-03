import userEvent from "@testing-library/user-event";

import { setupUsersEndpoints } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import type { Member } from "metabase-types/api";
import { createMockGroup, createMockUser } from "metabase-types/api/mocks";

import { AddMemberRow } from "./AddMemberRow";

it("preserves the focused person when someone else is added to the group", async () => {
  const group = createMockGroup({ id: 15 });
  const alice = createMockUser({ id: 1, common_name: "Alice" });
  const bob = createMockUser({ id: 2, common_name: "Bob" });
  const carol = createMockUser({ id: 3, common_name: "Carol" });
  setupUsersEndpoints([alice, bob, carol]);
  const onDone = jest.fn<void, [number[]]>();
  const renderRow = (members: Member[]) => (
    <table>
      <tbody>
        <AddMemberRow
          group={{ ...group, members }}
          members={members}
          onDone={onDone}
          onCancel={() => {}}
        />
      </tbody>
    </table>
  );
  const { rerender } = renderWithProviders(renderRow([]));
  const bobButton = await screen.findByRole("button", { name: /Bob/ });
  bobButton.focus();

  rerender(
    renderRow([
      {
        user_id: alice.id,
        group_id: group.id,
        membership_id: 9,
        email: alice.email,
        first_name: alice.first_name ?? "Alice",
        last_name: alice.last_name ?? "",
        is_group_manager: false,
        is_superuser: false,
      },
    ]),
  );
  expect(screen.getByRole("button", { name: /Bob/ })).toHaveFocus();
  await userEvent.keyboard("{Enter}");
  await userEvent.click(screen.getByRole("button", { name: "Add" }));
  expect(onDone).toHaveBeenCalledWith([bob.id]);
});
