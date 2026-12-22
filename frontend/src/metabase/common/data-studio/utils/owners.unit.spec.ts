import { type OwnerIdentity, countOwners } from "./owners";

type Item = { owner: OwnerIdentity | null };

const item = (owner: OwnerIdentity | null): Item => ({ owner });
const getOwner = ({ owner }: Item) => owner;

describe("countOwners", () => {
  it("counts each owner's items, most items first and then by name", () => {
    const ada = { key: "user:1", name: "Ada" };
    const bob = { key: "user:2", name: "Bob" };
    const cy = { key: "email:cy@example.com", name: "cy@example.com" };

    const { owners, unownedCount } = countOwners(
      [item(cy), item(bob), item(ada), item(bob)],
      getOwner,
    );

    expect(owners).toEqual([
      { ...bob, itemCount: 2 },
      { ...ada, itemCount: 1 },
      { ...cy, itemCount: 1 },
    ]);
    expect(unownedCount).toBe(0);
  });

  it("counts two owners with the same name separately", () => {
    const { owners } = countOwners(
      [
        item({ key: "user:1", name: "Sam Lee" }),
        item({ key: "user:2", name: "Sam Lee" }),
      ],
      getOwner,
    );

    expect(owners).toHaveLength(2);
  });

  it("counts items without an owner apart", () => {
    const { owners, unownedCount } = countOwners(
      [item(null), item({ key: "user:1", name: "Ada" }), item(null)],
      getOwner,
    );

    expect(owners).toEqual([{ key: "user:1", name: "Ada", itemCount: 1 }]);
    expect(unownedCount).toBe(2);
  });
});
