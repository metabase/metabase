import type { HttpActionParameter } from "metabase-types/api";

import { updateHttpActionParameter } from "./utils";

describe("updateHttpActionParameter", () => {
  it("keeps only what the new type has", () => {
    expect(
      updateHttpActionParameter(
        {
          slug: "discount",
          type: "number",
          name: "Discount",
          required: true,
          default: 5,
          min: 0,
          max: 50,
        },
        { type: "enum" },
      ),
    ).toEqual({
      slug: "discount",
      type: "enum",
      name: "Discount",
      required: true,
      values: [],
    });
  });

  it("leaves out what is cleared", () => {
    expect(
      updateHttpActionParameter(
        { slug: "reason", type: "string", name: "Reason", max_length: 500 },
        { name: undefined, max_length: undefined },
      ),
    ).toEqual({ slug: "reason", type: "string" });
  });

  it("keeps what isn't changed as it is", () => {
    expect(
      updateHttpActionParameter(
        {
          slug: "reason",
          type: "string",
          name: "",
          description: null,
          required: false,
          hidden: false,
        },
        { max_length: 500 },
      ),
    ).toEqual({
      slug: "reason",
      type: "string",
      name: "",
      description: null,
      required: false,
      hidden: false,
      max_length: 500,
    });
  });

  it("drops a default that isn't of the type", () => {
    expect(
      updateHttpActionParameter(
        { slug: "count", type: "number", default: 1.5 },
        { type: "integer" },
      ),
    ).toEqual({ slug: "count", type: "integer" });
  });

  describe("lists", () => {
    it("makes a scalar the items of a list, with its limits, and drops its default", () => {
      expect(
        updateHttpActionParameter(
          {
            slug: "labels",
            type: "string",
            required: true,
            default: "bug",
            max_length: 50,
          },
          { type: "list" },
        ),
      ).toEqual({
        slug: "labels",
        type: "list",
        required: true,
        items: { type: "string", max_length: 50 },
      });
    });

    it("makes a boolean a list of strings", () => {
      expect(
        updateHttpActionParameter(
          { slug: "flags", type: "boolean", default: true },
          { type: "list" },
        ),
      ).toEqual({ slug: "flags", type: "list", items: { type: "string" } });
    });

    it("keeps only the limits the new item type has, and the item counts", () => {
      expect(
        updateHttpActionParameter(
          {
            slug: "ids",
            type: "list",
            items: { type: "string", max_length: 10 },
            min_items: 1,
            max_items: 5,
          },
          { items: { type: "integer" } },
        ),
      ).toEqual({
        slug: "ids",
        type: "list",
        items: { type: "integer" },
        min_items: 1,
        max_items: 5,
      });
    });

    it("changes and clears an item limit", () => {
      const parameter = updateHttpActionParameter(
        { slug: "ids", type: "list", items: { type: "integer", min: 1 } },
        { items: { max: 9 } },
      );
      expect(parameter).toEqual({
        slug: "ids",
        type: "list",
        items: { type: "integer", min: 1, max: 9 },
      });
      expect(
        updateHttpActionParameter(parameter, { items: { min: undefined } }),
      ).toEqual({
        slug: "ids",
        type: "list",
        items: { type: "integer", max: 9 },
      });
    });

    it("keeps the default only when every item is of the new item type", () => {
      const parameter: HttpActionParameter = {
        slug: "ids",
        type: "list",
        items: { type: "integer" },
        default: [1, 2],
      };
      expect(
        updateHttpActionParameter(parameter, { items: { type: "number" } }),
      ).toEqual({ ...parameter, items: { type: "number" } });
      expect(
        updateHttpActionParameter(parameter, { items: { type: "string" } }),
      ).toEqual({ slug: "ids", type: "list", items: { type: "string" } });
    });

    it("drops a list's items, item counts and default for a scalar type", () => {
      expect(
        updateHttpActionParameter(
          {
            slug: "ids",
            type: "list",
            items: { type: "integer", min: 1 },
            min_items: 1,
            max_items: 5,
            default: [1],
          },
          { type: "integer" },
        ),
      ).toEqual({ slug: "ids", type: "integer" });
    });
  });
});
