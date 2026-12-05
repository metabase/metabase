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
});
