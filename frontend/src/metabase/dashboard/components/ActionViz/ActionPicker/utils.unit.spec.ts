import {
  createMockCollection,
  createMockQueryAction,
} from "metabase-types/api/mocks";

import { sortAndGroupActions, sortCollections } from "./utils";

const testActions = [
  createMockQueryAction({ id: 2, name: "Bear Action", collection_id: 1 }),
  createMockQueryAction({ id: 4, name: "Dog Action", collection_id: 2 }),
  createMockQueryAction({ id: 3, name: "Cat Action", collection_id: 2 }),
  createMockQueryAction({
    id: 5,
    name: "Elephant Action",
    collection_id: null,
  }),
  createMockQueryAction({ id: 1, name: "aardvark Action", collection_id: 1 }),
];

describe("Actions > ActionPicker", () => {
  describe("sortAndGroupActions", () => {
    it("should sort actions by name within each collection, root actions under root", () => {
      expect(sortAndGroupActions(testActions)).toEqual({
        1: [testActions[4], testActions[0]],
        2: [testActions[2], testActions[1]],
        root: [testActions[3]],
      });
    });
  });

  describe("sortCollections", () => {
    it("should put the root collection first and sort the rest by name", () => {
      const root = createMockCollection({ id: "root", name: "Data actions" });
      const zebra = createMockCollection({ id: 1, name: "zebra" });
      const apple = createMockCollection({ id: 2, name: "Apple" });

      expect(sortCollections([zebra, root, apple])).toEqual([
        root,
        apple,
        zebra,
      ]);
    });
  });
});
