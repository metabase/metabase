import userEvent from "@testing-library/user-event";
import { useFormikContext } from "formik";
import { useEffect } from "react";

import { renderWithProviders, screen, within } from "__support__/ui";
import { FormProvider } from "metabase/forms";
import type {
  ActionTestResult,
  HttpActionDefinition,
} from "metabase-types/api";
import { createMockActionTestResult } from "metabase-types/api/mocks";

import {
  type HttpRequestFormValues,
  toFormValues,
} from "../../hooks/use-http-request-form";
import { type FormErrors, HttpActionFormFields } from "../HttpActionForm";

import { HttpResponseEditor } from "./HttpResponseEditor";

const LOOKUP_DEAL: HttpActionDefinition = {
  request: {
    method: "GET",
    url: "https://crm.acme.com/deals/{{params.deal_id}}",
  },
  response: { result: { id: "string" } },
};

type SetupOpts = {
  definition?: HttpActionDefinition;
  cacheTtlSeconds?: number;
  testRun?: ActionTestResult;
  errors?: FormErrors;
};

function setup({
  definition = LOOKUP_DEAL,
  cacheTtlSeconds,
  testRun,
  errors = {},
}: SetupOpts = {}) {
  const onValuesChange = jest.fn<void, [HttpRequestFormValues]>();
  const cache =
    cacheTtlSeconds !== undefined
      ? { ttl_seconds: cacheTtlSeconds }
      : undefined;
  renderWithProviders(
    <FormProvider
      initialValues={toFormValues("lookupDeal", {
        ...definition,
        response: { ...definition.response, cache },
      })}
      onSubmit={jest.fn()}
    >
      <HttpActionFormFields errors={errors} readOnly={false}>
        <HttpResponseEditor testRun={testRun} isTestRunStale={false} />
        <ValuesProbe onChange={onValuesChange} />
      </HttpActionFormFields>
    </FormProvider>,
  );
  return { onValuesChange };
}

function ValuesProbe({
  onChange,
}: {
  onChange: (values: HttpRequestFormValues) => void;
}) {
  const { values } = useFormikContext<HttpRequestFormValues>();
  useEffect(() => onChange(values), [values, onChange]);
  return null;
}

function getCacheRegion() {
  return screen.getByRole("region", { name: "Cache" });
}

function getCacheInput() {
  return within(getCacheRegion()).getByRole("textbox", {
    name: "Reuse a successful result for",
  });
}

function withRequest(
  request: Partial<HttpActionDefinition["request"]>,
): HttpActionDefinition {
  return { ...LOOKUP_DEAL, request: { ...LOOKUP_DEAL.request, ...request } };
}

describe("HttpResponseEditor success statuses", () => {
  it("lists what the server refuses about one of the statuses under them", () => {
    setup({
      errors: {
        "http_action.response.success_status[0]": "should be at most 599",
      },
    });

    expect(
      within(
        screen.getByRole("region", { name: "Success statuses" }),
      ).getByText("should be at most 599"),
    ).toBeInTheDocument();
  });
});

describe("HttpResponseEditor cache", () => {
  it("is off by default", () => {
    setup();

    expect(getCacheInput()).toHaveValue("");
    expect(getCacheInput()).toHaveAttribute("placeholder", "Off");
    expect(getCacheInput()).toBeEnabled();
  });

  it("shows the seconds an action caches for, and changes them", async () => {
    const { onValuesChange } = setup({ cacheTtlSeconds: 300 });

    expect(getCacheInput()).toHaveValue("300");
    await userEvent.clear(getCacheInput());
    await userEvent.type(getCacheInput(), "60");

    expect(
      onValuesChange.mock.lastCall?.[0].http_action.response.cache,
    ).toEqual({ ttl_seconds: 60 });
  });

  it("says that a shared result tells a viewer someone read the same parameters, and how to keep results per user", () => {
    setup();

    expect(getCacheRegion()).toHaveTextContent(
      "a shared result tells a viewer that someone read the same parameters within that time",
    );
    expect(getCacheRegion()).toHaveTextContent(
      "send the user's identity or use {{user.id}}",
    );
  });

  it("disables the cache while the request can't have one, with the reason", () => {
    setup({ definition: withRequest({ method: "PUT" }) });

    expect(getCacheInput()).toBeDisabled();
    expect(
      within(getCacheRegion()).getByText(
        "A PUT request writes, so it can't cache its result.",
      ),
    ).toBeInTheDocument();
  });

  it("leaves the cache of a GraphQL mutation enabled, and shows the server's error at http_action.response.cache", () => {
    const message =
      "A GraphQL mutation or subscription writes, so it can't cache its result.";
    setup({
      definition: withRequest({
        method: "POST",
        body: { type: "graphql", query: "mutation { issueCreate { id } }" },
      }),
      errors: { "http_action.response.cache": message },
    });

    expect(getCacheInput()).toBeEnabled();
    expect(within(getCacheRegion()).getByText(message)).toBeInTheDocument();
  });

  it("keeps a cache that the request can't have editable, so it can be cleared", () => {
    setup({ definition: withRequest({ method: "PUT" }), cacheTtlSeconds: 60 });

    expect(getCacheInput()).toBeEnabled();
  });

  it("warns when the method is POST and the body isn't graphql", () => {
    setup({
      definition: withRequest({
        method: "POST",
        body: { type: "json", content: { id: "{{params.deal_id}}" } },
      }),
      cacheTtlSeconds: 60,
    });

    expect(getCacheInput()).toBeEnabled();
    expect(
      within(getCacheRegion()).getByText(
        "Only cache a request that reads, such as a GraphQL query.",
      ),
    ).toBeInTheDocument();
  });

  it.each([
    withRequest({
      method: "POST",
      body: { type: "graphql", query: "{ mutationLog { id } }" },
    }),
    LOOKUP_DEAL,
  ])("shows no warning for a GraphQL query or a GET", (definition) => {
    setup({ definition, cacheTtlSeconds: 60 });

    expect(
      screen.queryByText(
        "Only cache a request that reads, such as a GraphQL query.",
      ),
    ).not.toBeInTheDocument();
    expect(getCacheInput()).toBeEnabled();
  });

  it.each([
    ["no-store", "no-store"],
    ["private, max-age=0", "private"],
    ["public, max-age=30", "max-age=30"],
  ])(
    "notes an upstream %j after a test, which the setting overrides",
    (cacheControl, directive) => {
      setup({
        cacheTtlSeconds: 60,
        testRun: createMockActionTestResult({
          response: {
            status: 200,
            headers: { "Cache-Control": cacheControl },
            body: "{}",
            truncated: false,
          },
        }),
      });

      expect(
        within(getCacheRegion()).getByText(
          `The last test response says Cache-Control: ${directive}. The setting here overrides it.`,
        ),
      ).toBeInTheDocument();
    },
  );

  it("notes no upstream max-age that's at least the seconds set", () => {
    setup({
      cacheTtlSeconds: 60,
      testRun: createMockActionTestResult({
        response: {
          status: 200,
          headers: { "cache-control": "max-age=60" },
          body: "{}",
          truncated: false,
        },
      }),
    });

    expect(
      within(getCacheRegion()).queryByText(/The last test response says/),
    ).not.toBeInTheDocument();
  });
});

describe("HttpResponseEditor result fields", () => {
  it("says in plain text that the app gets an empty result until a field is added, which brings the column names", async () => {
    setup({ definition: { ...LOOKUP_DEAL, response: {} } });
    const result = screen.getByRole("region", { name: "Result" });
    const emptyMessage = "No result fields. The app gets an empty result.";

    expect(within(result).getByText(emptyMessage)).toBeInTheDocument();
    expect(
      within(result).queryByRole("img", { name: "Empty dashboard" }),
    ).not.toBeInTheDocument();
    expect(within(result).queryByText("Path")).not.toBeInTheDocument();

    await userEvent.click(
      within(result).getByRole("button", { name: /Add field/ }),
    );

    expect(within(result).queryByText(emptyMessage)).not.toBeInTheDocument();
    expect(within(result).getByText("Path")).toBeInTheDocument();
  });
});

describe("HttpResponseEditor result path picker", () => {
  it("shows only the first 10 items of a list", async () => {
    setup({
      testRun: createMockActionTestResult({
        response: {
          status: 200,
          headers: {},
          body: JSON.stringify({
            items: Array.from({ length: 50 }, (_, id) => ({ id })),
          }),
          truncated: false,
        },
      }),
    });

    await userEvent.click(
      within(screen.getByRole("region", { name: "Result" })).getByRole(
        "button",
        { name: "Pick from the last test response" },
      ),
    );

    expect(
      await screen.findByRole("button", { name: "items[9]" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "items[9].id" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "items[10]" }),
    ).not.toBeInTheDocument();
    expect(screen.getByText("and 40 more")).toBeInTheDocument();
  });

  it("opens on a deeply nested response and keeps the editor on screen", async () => {
    const depth = 1000;
    setup({
      testRun: createMockActionTestResult({
        response: {
          status: 200,
          headers: {},
          body: "[".repeat(depth) + "1" + "]".repeat(depth),
          truncated: false,
        },
      }),
    });

    await userEvent.click(
      within(screen.getByRole("region", { name: "Result" })).getByRole(
        "button",
        { name: "Pick from the last test response" },
      ),
    );

    expect(
      await screen.findByRole("button", { name: "[0]" }),
    ).toBeInTheDocument();
    expect(screen.getByRole("region", { name: "Result" })).toBeInTheDocument();
  });

  it("offers paths 20 levels deep, and shows what is deeper as a value", async () => {
    const depth = 25;
    setup({
      testRun: createMockActionTestResult({
        response: {
          status: 200,
          headers: {},
          body: "[".repeat(depth) + "1" + "]".repeat(depth),
          truncated: false,
        },
      }),
    });

    await userEvent.click(
      within(screen.getByRole("region", { name: "Result" })).getByRole(
        "button",
        { name: "Pick from the last test response" },
      ),
    );

    expect(
      await screen.findByRole("button", { name: "[0]".repeat(20) }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "[0]".repeat(21) }),
    ).not.toBeInTheDocument();
    expect(screen.getByText("[[[[[1]]]]]")).toBeInTheDocument();
  });

  it("shows only the first 100 fields of an object", async () => {
    setup({
      testRun: createMockActionTestResult({
        response: {
          status: 200,
          headers: {},
          body: JSON.stringify(
            Object.fromEntries(
              Array.from({ length: 150 }, (_, index) => [`f${index}`, index]),
            ),
          ),
          truncated: false,
        },
      }),
    });

    await userEvent.click(
      within(screen.getByRole("region", { name: "Result" })).getByRole(
        "button",
        { name: "Pick from the last test response" },
      ),
    );

    expect(
      await screen.findByRole("button", { name: "f99" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "f100" }),
    ).not.toBeInTheDocument();
    expect(screen.getByText("and 50 more")).toBeInTheDocument();
  });
});
