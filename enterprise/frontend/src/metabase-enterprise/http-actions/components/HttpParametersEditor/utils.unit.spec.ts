import type { HttpActionParameter } from "metabase-types/api";

import type { HttpActionParameterFields } from "../HttpParameterInputs";

import { updateHttpActionParameter } from "./utils";

describe("updateHttpActionParameter", () => {
  it.each<{
    title: string;
    parameter: HttpActionParameter;
    changes: Partial<HttpActionParameterFields>;
    updated: HttpActionParameter;
  }>([
    {
      title: "keeps only what the new type has",
      parameter: {
        slug: "discount",
        type: "number",
        name: "Discount",
        required: true,
        default: 5,
        min: 0,
        max: 50,
      },
      changes: { type: "enum" },
      updated: {
        slug: "discount",
        type: "enum",
        name: "Discount",
        required: true,
        values: [],
      },
    },
    {
      title: "leaves out what is cleared",
      parameter: {
        slug: "reason",
        type: "string",
        name: "Reason",
        max_length: 500,
      },
      changes: { name: undefined, max_length: undefined },
      updated: { slug: "reason", type: "string" },
    },
    {
      title: "keeps what isn't changed as it is",
      parameter: {
        slug: "reason",
        type: "string",
        name: "",
        description: null,
        required: false,
        hidden: false,
      },
      changes: { max_length: 500 },
      updated: {
        slug: "reason",
        type: "string",
        name: "",
        description: null,
        required: false,
        hidden: false,
        max_length: 500,
      },
    },
    {
      title: "drops a default that isn't of the type",
      parameter: { slug: "count", type: "number", default: 1.5 },
      changes: { type: "integer" },
      updated: { slug: "count", type: "integer" },
    },
    {
      title:
        "makes a scalar the items of a list, with its limits, and drops its default",
      parameter: {
        slug: "labels",
        type: "string",
        required: true,
        default: "bug",
        max_length: 50,
      },
      changes: { type: "list" },
      updated: {
        slug: "labels",
        type: "list",
        required: true,
        items: { type: "string", max_length: 50 },
      },
    },
    {
      title: "makes a boolean a list of strings",
      parameter: { slug: "flags", type: "boolean", default: true },
      changes: { type: "list" },
      updated: { slug: "flags", type: "list", items: { type: "string" } },
    },
    {
      title: "keeps only the limits the new item type has, and the item counts",
      parameter: {
        slug: "ids",
        type: "list",
        items: { type: "string", max_length: 10 },
        min_items: 1,
        max_items: 5,
      },
      changes: { items: { type: "integer" } },
      updated: {
        slug: "ids",
        type: "list",
        items: { type: "integer" },
        min_items: 1,
        max_items: 5,
      },
    },
    {
      title: "changes an item limit",
      parameter: {
        slug: "ids",
        type: "list",
        items: { type: "integer", min: 1 },
      },
      changes: { items: { max: 9 } },
      updated: {
        slug: "ids",
        type: "list",
        items: { type: "integer", min: 1, max: 9 },
      },
    },
    {
      title: "clears an item limit",
      parameter: {
        slug: "ids",
        type: "list",
        items: { type: "integer", min: 1, max: 9 },
      },
      changes: { items: { min: undefined } },
      updated: {
        slug: "ids",
        type: "list",
        items: { type: "integer", max: 9 },
      },
    },
    {
      title: "keeps the default when every item is of the new item type",
      parameter: {
        slug: "ids",
        type: "list",
        items: { type: "integer" },
        default: [1, 2],
      },
      changes: { items: { type: "number" } },
      updated: {
        slug: "ids",
        type: "list",
        items: { type: "number" },
        default: [1, 2],
      },
    },
    {
      title: "drops the default when an item isn't of the new item type",
      parameter: {
        slug: "ids",
        type: "list",
        items: { type: "integer" },
        default: [1, 2],
      },
      changes: { items: { type: "string" } },
      updated: { slug: "ids", type: "list", items: { type: "string" } },
    },
    {
      title: "drops a list's items, item counts and default for a scalar type",
      parameter: {
        slug: "ids",
        type: "list",
        items: { type: "integer", min: 1 },
        min_items: 1,
        max_items: 5,
        default: [1],
      },
      changes: { type: "integer" },
      updated: { slug: "ids", type: "integer" },
    },
  ])("$title", ({ parameter, changes, updated }) => {
    expect(updateHttpActionParameter(parameter, changes)).toEqual(updated);
  });

  it.each([
    { type: "number", isKept: true },
    { type: "string", isKept: false },
  ] as const)(
    "keeps a number's half-typed text, NaN, as a default only of a number: $type",
    ({ type, isKept }) => {
      const parameter = updateHttpActionParameter(
        { slug: "count", type: "integer", default: NaN },
        { type },
      );
      expect("default" in parameter).toBe(isKept);
    },
  );
});
