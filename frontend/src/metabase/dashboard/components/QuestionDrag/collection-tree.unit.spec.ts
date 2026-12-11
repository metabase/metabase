import { createMockCollection } from "metabase-types/api/mocks";

import { ROOT_FOLDER, buildCollectionTree } from "./collection-tree";

type Item = { name: string; collectionId: number | null };

const COLLECTIONS = [
  createMockCollection({ id: "root", name: "Our analytics", location: null }),
  createMockCollection({ id: 1, name: "Shop", location: "/" }),
  createMockCollection({ id: 2, name: "Europe", location: "/1/" }),
  createMockCollection({ id: 3, name: "Empty", location: "/" }),
  createMockCollection({ id: 4, name: "Library", location: "/" }),
  createMockCollection({
    id: 5,
    name: "Metrics",
    location: "/4/",
    type: "library-metrics",
  }),
  createMockCollection({ id: 6, name: "Finance", location: "/4/5/" }),
];

interface SetupOpts {
  items: Item[];
  isLibraryLifted?: boolean;
}

const setup = ({ items, isLibraryLifted = false }: SetupOpts) =>
  buildCollectionTree({
    items,
    collections: COLLECTIONS,
    getCollectionId: (item) => item.collectionId,
    liftedType: isLibraryLifted ? "library-metrics" : undefined,
  });

const getNames = (things: { name: string }[]) =>
  things.map((thing) => thing.name);

describe("buildCollectionTree", () => {
  it("lists only the collections that lead to an item, and the items of the top", () => {
    const tree = setup({
      items: [
        { name: "Orders", collectionId: null },
        { name: "Refunds in Europe", collectionId: 2 },
      ],
    });

    expect(getNames(tree.getFolders(ROOT_FOLDER))).toEqual(["Shop"]);
    expect(getNames(tree.getItems(ROOT_FOLDER))).toEqual(["Orders"]);
    expect(getNames(tree.getFolders(1))).toEqual(["Europe"]);
    expect(tree.getItems(1)).toEqual([]);
    expect(getNames(tree.getItems(2))).toEqual(["Refunds in Europe"]);
    expect(tree.hasFolder(3)).toBe(false);
  });

  it("gives the path from the top down to a collection", () => {
    const tree = setup({ items: [{ name: "Refunds", collectionId: 2 }] });

    expect(getNames(tree.getPath(2))).toEqual(["Shop", "Europe"]);
    expect(tree.getPath(ROOT_FOLDER)).toEqual([]);
  });

  it("puts what is in a lifted collection at the top, and sorts by name", () => {
    const tree = setup({
      isLibraryLifted: true,
      items: [
        { name: "Revenue", collectionId: 5 },
        { name: "ARR", collectionId: 5 },
        { name: "Margin", collectionId: 6 },
        { name: "Orders", collectionId: 1 },
      ],
    });

    expect(getNames(tree.getItems(ROOT_FOLDER))).toEqual(["ARR", "Revenue"]);
    expect(getNames(tree.getFolders(ROOT_FOLDER))).toEqual(["Finance", "Shop"]);
    expect(getNames(tree.getPath(6))).toEqual(["Finance"]);
  });

  it("puts an item of a collection that isn't listed at the top", () => {
    const tree = setup({ items: [{ name: "Hidden", collectionId: 99 }] });

    expect(getNames(tree.getItems(ROOT_FOLDER))).toEqual(["Hidden"]);
    expect(tree.getFolders(ROOT_FOLDER)).toEqual([]);
  });
});
