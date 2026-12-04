import type {
  ActionProviderTemplate,
  HttpActionProviderDefinition,
  HttpActionProviderParameter,
} from "metabase-types/api";
import { createMockActionProviderTemplate } from "metabase-types/api/mocks";

import { getHttpProviderActionClientErrors } from "./errors";
import {
  getHttpProviderActionDefinition,
  getMissingConfigMessage,
  isSameProviderDefinition,
  setBinding,
  setConfigValue,
  updateParameterOverride,
} from "./utils";

const STORED: HttpActionProviderDefinition = {
  template: "tracker/create_ticket",
  config: { project: "web" },
  secrets: {},
  parameters: { note: {}, title: { max_length: 120 } },
  sign_identity: false,
};

describe("setConfigValue", () => {
  it("drops a cleared value, and the map once it's empty", () => {
    expect(setConfigValue(STORED, "project", "")).toEqual({
      ...STORED,
      config: undefined,
    });
  });
});

describe("setBinding", () => {
  it("needs no binding for a slot that reads its own name", () => {
    const bound = setBinding(STORED, "env", "tracker_api_url", "ops_url");
    expect(bound.env).toEqual({ tracker_api_url: "ops_url" });
    expect(
      setBinding(bound, "env", "tracker_api_url", "tracker_api_url").env,
    ).toBeUndefined();
  });
});

describe("updateParameterOverride", () => {
  it("drops a field set to undefined, and the override once it's empty", () => {
    const narrowed = updateParameterOverride(STORED, "title", {
      max_length: undefined,
    });
    expect(narrowed.parameters).toEqual({ note: {} });
  });

  it("leaves the other overrides as they are", () => {
    const narrowed = updateParameterOverride(STORED, "kind", {
      values: ["bug"],
    });
    expect(narrowed.parameters).toEqual({
      note: {},
      title: { max_length: 120 },
      kind: { values: ["bug"] },
    });
  });

  it("merges a change of a list's items into the override's items", () => {
    const narrowed = updateParameterOverride(
      updateParameterOverride(STORED, "ids", { items: { min: 1 } }),
      "ids",
      { items: { max: 5 } },
    );
    expect(narrowed.parameters?.ids).toEqual({ items: { min: 1, max: 5 } });
  });

  it("drops an item limit set to undefined, and the items once they're empty", () => {
    const narrowed = updateParameterOverride(
      updateParameterOverride(STORED, "ids", { items: { max_length: 10 } }),
      "ids",
      { items: { max_length: undefined } },
    );
    expect(narrowed.parameters).toEqual(STORED.parameters);
  });
});

describe("isSameProviderDefinition", () => {
  it("counts an empty map and an empty override as none", () => {
    expect(
      isSameProviderDefinition(STORED, {
        template: STORED.template,
        config: { project: "web" },
        parameters: { title: { max_length: 120 } },
        sign_identity: false,
      }),
    ).toBe(true);
  });
});

describe("getHttpProviderActionDefinition", () => {
  it("writes back a part that means what it means as stored", () => {
    const definition = setBinding(
      setBinding(STORED, "secrets", "tracker_token", "ops_token"),
      "secrets",
      "tracker_token",
      "tracker_token",
    );
    expect(
      getHttpProviderActionDefinition({ name: "x", definition }, STORED),
    ).toEqual(STORED);
  });

  it.each([{ ttl_seconds: 60 }, false as const])(
    "keeps a cache set in git, %j, when another field changes",
    (cache) => {
      const stored = { ...STORED, cache };

      expect(
        getHttpProviderActionDefinition(
          { name: "x", definition: setConfigValue(stored, "project", "app") },
          stored,
        ),
      ).toEqual({ ...stored, config: { project: "app" } });
    },
  );

  it("leaves out the parts an edit cleared", () => {
    expect(
      getHttpProviderActionDefinition(
        { name: "x", definition: setConfigValue(STORED, "project", "") },
        undefined,
      ),
    ).not.toHaveProperty("config");
  });
});

describe("getMissingConfigMessage", () => {
  const template = createMockActionProviderTemplate({
    config: [
      { slug: "project", name: "Project", type: "string", required: true },
      {
        slug: "board",
        name: "Board",
        type: "string",
        required: true,
        default: "main",
      },
    ],
  });

  it("names a required entry without a value or a default", () => {
    expect(
      getMissingConfigMessage({ template: "tracker/create_ticket" }, template),
    ).toBe("Project needs a value.");
    expect(getMissingConfigMessage(STORED, template)).toBeUndefined();
  });
});

describe("getHttpProviderActionClientErrors", () => {
  const template = createMockActionProviderTemplate({
    parameters: [
      { slug: "ids", type: "list", items: { type: "integer" } },
      { slug: "scores", type: "list", items: { type: "number" } },
    ],
  });
  const getErrors = (
    parameters: Record<string, HttpActionProviderParameter>,
    knownTemplate: ActionProviderTemplate | undefined,
  ) =>
    getHttpProviderActionClientErrors(
      { name: "fileTicket", definition: { ...STORED, parameters } },
      knownTemplate,
    );

  it("refuses a list default item that isn't of the template's item type, at the override's default", () => {
    expect(
      getErrors(
        { ids: { default: [1, "1.5"] }, scores: { default: ["x"] } },
        template,
      ),
    ).toEqual({
      "http_action_provider.parameters.ids.default":
        "Item 2: Enter a whole number.",
      "http_action_provider.parameters.scores.default":
        "Item 1: Enter a number.",
    });
  });

  it("leaves a default of a parameter the template lacks, or of a template not known yet, to the server", () => {
    expect(getErrors({ other: { default: ["x"] } }, template)).toEqual({});
    expect(getErrors({ ids: { default: ["x"] } }, undefined)).toEqual({});
  });

  it("asks for a number in an item limit while its text isn't one", () => {
    expect(
      getErrors({ labels: { items: { max_length: NaN } } }, template),
    ).toEqual({
      "http_action_provider.parameters.labels.items.max_length":
        "Enter a number.",
    });
  });
});
