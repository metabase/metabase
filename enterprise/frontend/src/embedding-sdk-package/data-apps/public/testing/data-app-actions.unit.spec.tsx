import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";

import {
  LINEAR_PROJECTS,
  REQUEST_DISCOUNT,
} from "embedding-sdk-bundle/test/mocks/http-action";
import {
  type ActionExecuteError,
  useDataAppAction,
} from "embedding-sdk-package/hooks/public/use-action";
import { useActionInfiniteQuery } from "embedding-sdk-package/hooks/public/use-action-infinite-query";
import { useActionQuery } from "embedding-sdk-package/hooks/public/use-action-query";
import { defineAction } from "embedding-sdk-package/hooks/public/use-action/define-action";
import type { ActionParametersFromDefinition } from "embedding-sdk-package/hooks/public/use-action/types";
import {
  type MetabaseTestOptions,
  MetabaseTestProvider,
} from "embedding-sdk-package/testing/components/MetabaseTestProvider";

import {
  mockDataAppAction,
  mockDataAppActionError,
  mockDataAppActionNoAccess,
} from "./data-app-actions";

type RefundOrder = typeof REFUND_ORDER | typeof TABLE_REFUND_ORDER;

type RefundButtonProps = {
  action: RefundOrder;
  parameters: ActionParametersFromDefinition<RefundOrder>;
};

type SetupOpts = {
  dataAppActions?: MetabaseTestOptions["dataAppActions"];
} & (
  | {
      action?: typeof REFUND_ORDER;
      parameters?: ActionParametersFromDefinition<typeof REFUND_ORDER>;
    }
  | {
      action: typeof TABLE_REFUND_ORDER;
      parameters: ActionParametersFromDefinition<typeof TABLE_REFUND_ORDER>;
    }
);

const REFUND_ORDER = defineAction({
  entityId: "refundOrderEntity",
  kind: "row/update",
  parameters: {
    id: { jsType: "number", required: true },
    status: { jsType: "string", required: false },
  },
});

function FieldErrors({
  errors,
}: {
  errors: ActionExecuteError["data"]["errors"];
}) {
  return (
    <p>
      {errors === undefined
        ? "No field errors"
        : `Field errors ${JSON.stringify(errors)}`}
    </p>
  );
}

function DiscountButton({ parameters }: { parameters: { deal_id: number } }) {
  const { execute, result, canExecute } = useDataAppAction(REQUEST_DISCOUNT);

  return (
    <div>
      <button
        disabled={!canExecute}
        onClick={() => execute(parameters).catch(() => null)}
      >
        Request
      </button>
      {result && <p>Discount {result.status}</p>}
    </div>
  );
}

function UncheckedDiscountButton() {
  const { execute, error } = useDataAppAction(REQUEST_DISCOUNT);

  return (
    <div>
      <button onClick={() => execute({ deal_id: 7 }).catch(() => null)}>
        Request anyway
      </button>
      {error && (
        <p>
          {error.status} {error.data.errorCode}
        </p>
      )}
    </div>
  );
}

function ProjectsReader({
  parameters,
}: {
  parameters: { first: number; after?: string };
}) {
  const { data, error, fetchedAt, isLoading } = useActionQuery(
    LINEAR_PROJECTS,
    parameters,
  );

  return (
    <div>
      {isLoading && <p>Loading</p>}
      {data && <p>Cursor {data.end_cursor}</p>}
      {fetchedAt !== null && <p>Fetched</p>}
      {error && (
        <>
          <p>
            {error.data.message}
            {error.data.errorCode &&
              ` (${error.data.errorCode}, upstream ${error.data.upstreamStatus}, retry after ${error.retryAfter} s)`}
          </p>
          <FieldErrors errors={error.data.errors} />
        </>
      )}
    </div>
  );
}

function ProjectsPager() {
  const { pages, hasNextPage, fetchNextPage, refetch, error } =
    useActionInfiniteQuery(LINEAR_PROJECTS, {
      params: { first: 50 },
      getNextParams: (lastPage) =>
        lastPage.has_next_page === true && lastPage.end_cursor !== undefined
          ? { first: 50, after: lastPage.end_cursor }
          : null,
    });

  return (
    <div>
      <p>Cursors {pages.map((page) => page.end_cursor).join(", ")}</p>
      {hasNextPage && (
        <button onClick={() => fetchNextPage()}>Next page</button>
      )}
      <button onClick={() => refetch()}>Refetch</button>
      {error && <p>Pager error {error.data.message}</p>}
    </div>
  );
}

// An app built for Metabase 65 or 66 defines an action by its table, whose
// fields are its parameters.
const TABLE_REFUND_ORDER = defineAction({
  entityId: "refundOrderEntity",
  kind: "row/update",
  table: {
    type: "table",
    id: 1,
    fields: {
      id: {
        type: "column",
        fieldId: 100,
        tableId: 1,
        name: "ID",
        slug: "id",
        jsType: "number",
      },
      status: {
        type: "column",
        fieldId: 101,
        tableId: 1,
        name: "STATUS",
        slug: "status",
        jsType: "string",
      },
    },
  },
});

function RefundButton({ action, parameters }: RefundButtonProps) {
  const { execute, result, error } = useDataAppAction(action);
  const [thrownMessage, setThrownMessage] = useState("");

  function handleClick() {
    return execute(parameters).catch((thrown: unknown) =>
      setThrownMessage(thrown instanceof Error ? thrown.message : ""),
    );
  }

  return (
    <div>
      <button onClick={handleClick}>Refund</button>
      {result && <p>Refunded {result["rows-updated"]} order</p>}
      {error && <p>{error.data.message}</p>}
      {error?.data.errors?.status && <p>{error.data.errors.status}</p>}
      {error && <FieldErrors errors={error.data.errors} />}
      {thrownMessage && <p>{thrownMessage}</p>}
    </div>
  );
}

async function setup({
  action = REFUND_ORDER,
  parameters = { id: 1 },
  dataAppActions,
}: SetupOpts = {}) {
  render(
    <MetabaseTestProvider dataAppActions={dataAppActions}>
      <RefundButton action={action} parameters={parameters} />
    </MetabaseTestProvider>,
  );

  await userEvent.click(await screen.findByRole("button", { name: "Refund" }));
}

describe("mockDataAppAction", () => {
  it("resolves action with mocked result and records parameters", async () => {
    const refund = mockDataAppAction(REFUND_ORDER, { "rows-updated": 1 });

    await setup({
      parameters: { id: 7, status: "refunded" },
      dataAppActions: [refund],
    });

    expect(await screen.findByText("Refunded 1 order")).toBeInTheDocument();
    expect(refund.calls()).toEqual([
      { parameters: { id: 7, status: "refunded" } },
    ]);
    expect(refund.lastCall()).toEqual({
      parameters: { id: 7, status: "refunded" },
    });
  });

  it("rejects action that has no mock", async () => {
    await setup();

    expect(
      await screen.findByText(/No mock for action "refundOrderEntity"/),
    ).toBeInTheDocument();
  });

  it("rejects parameters that do not match action", async () => {
    const refund = mockDataAppAction(REFUND_ORDER, { "rows-updated": 1 });

    // @ts-expect-error `id` is a number; the mock checks it at runtime too
    await setup({ parameters: { id: "7" }, dataAppActions: [refund] });

    expect(
      await screen.findByText(/"id" must be a number value/),
    ).toBeInTheDocument();
    expect(refund.calls()).toHaveLength(0);
  });

  it("rejects a parameter the action does not have", async () => {
    const refund = mockDataAppAction(REFUND_ORDER, { "rows-updated": 1 });

    await setup({
      // @ts-expect-error `note` is not a parameter of the action
      parameters: { id: 7, note: "Damaged" },
      dataAppActions: [refund],
    });

    expect(
      await screen.findByText(/"note" is not a parameter of the action/),
    ).toBeInTheDocument();
    expect(refund.calls()).toHaveLength(0);
  });

  it.each([
    { name: "without", parameters: { status: "refunded" } },
    { name: "with null for", parameters: { id: null } },
  ])("rejects a call $name a required parameter", async ({ parameters }) => {
    const refund = mockDataAppAction(REFUND_ORDER, { "rows-updated": 1 });

    // @ts-expect-error `id` is required; the mock checks it at runtime too
    await setup({ parameters, dataAppActions: [refund] });

    expect(await screen.findByText(/"id" is required/)).toBeInTheDocument();
    expect(refund.calls()).toHaveLength(0);
  });

  it("rejects null for an optional parameter, which the server would ignore", async () => {
    const refund = mockDataAppAction(REFUND_ORDER, { "rows-updated": 1 });

    // @ts-expect-error an optional parameter is left out, never null; the mock checks it at runtime too
    await setup({
      parameters: { id: 7, status: null },
      dataAppActions: [refund],
    });

    expect(
      await screen.findByText(
        /"status" can't be null: an action can't clear a column, so leave it out/,
      ),
    ).toBeInTheDocument();
    expect(refund.calls()).toHaveLength(0);
  });

  it("accepts null for a field of an older app's action defined by its table", async () => {
    const refund = mockDataAppAction(TABLE_REFUND_ORDER, {
      "rows-updated": 1,
    });

    await setup({
      action: TABLE_REFUND_ORDER,
      parameters: { id: 7, status: null },
      dataAppActions: [refund],
    });

    expect(await screen.findByText("Refunded 1 order")).toBeInTheDocument();
    expect(refund.calls()).toEqual([{ parameters: { id: 7, status: null } }]);
  });

  it("accepts the parameters of an older app's action defined by its table", async () => {
    const refund = mockDataAppAction(TABLE_REFUND_ORDER, {
      "rows-updated": 1,
    });

    await setup({
      action: TABLE_REFUND_ORDER,
      parameters: { id: 7, status: "refunded" },
      dataAppActions: [refund],
    });

    expect(await screen.findByText("Refunded 1 order")).toBeInTheDocument();
    expect(refund.calls()).toEqual([
      { parameters: { id: 7, status: "refunded" } },
    ]);
  });
});

describe("mockDataAppAction with an HTTP action", () => {
  it("lets the viewer run the action from a button that canExecute gates", async () => {
    const requestDiscount = mockDataAppAction(REQUEST_DISCOUNT, {
      status: "pending",
    });
    render(
      <MetabaseTestProvider dataAppActions={[requestDiscount]}>
        <DiscountButton parameters={{ deal_id: 7 }} />
      </MetabaseTestProvider>,
    );

    await userEvent.click(
      await screen.findByRole("button", { name: "Request" }),
    );

    expect(await screen.findByText("Discount pending")).toBeInTheDocument();
    expect(requestDiscount.calls()).toEqual([{ parameters: { deal_id: 7 } }]);
  });

  it("answers useActionQuery with the result for its parameters", async () => {
    const linearProjects = mockDataAppAction(LINEAR_PROJECTS, ({ after }) => ({
      end_cursor: after === undefined ? "c-1" : `${after}-next`,
    }));
    render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsReader parameters={{ first: 50, after: "c-4" }} />
      </MetabaseTestProvider>,
    );

    expect(await screen.findByText("Cursor c-4-next")).toBeInTheDocument();
    expect(screen.getByText("Fetched")).toBeInTheDocument();
    expect(linearProjects.lastCall()).toEqual({
      parameters: { first: 50, after: "c-4" },
    });
  });

  it("answers useActionInfiniteQuery with a page for each parameters, and every page again on refetch", async () => {
    const linearProjects = mockDataAppAction(LINEAR_PROJECTS, ({ after }) =>
      after === undefined
        ? { end_cursor: "c-1", has_next_page: true }
        : { end_cursor: "c-2", has_next_page: false },
    );
    render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsPager />
      </MetabaseTestProvider>,
    );
    expect(await screen.findByText("Cursors c-1")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Next page" }));

    expect(await screen.findByText("Cursors c-1, c-2")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Next page" }),
    ).not.toBeInTheDocument();
    expect(linearProjects.calls()).toEqual([
      { parameters: { first: 50 } },
      { parameters: { first: 50, after: "c-1" } },
    ]);

    await userEvent.click(screen.getByRole("button", { name: "Refetch" }));

    await waitFor(() => expect(linearProjects.calls()).toHaveLength(4));
    expect(linearProjects.calls().slice(2)).toEqual([
      { parameters: { first: 50 } },
      { parameters: { first: 50, after: "c-1" } },
    ]);
    expect(screen.getByText("Cursors c-1, c-2")).toBeInTheDocument();
  });

  it("answers every reader of the same parameters from one read, as the bundle keeps it", async () => {
    const linearProjects = mockDataAppAction(LINEAR_PROJECTS, {
      end_cursor: "c-1",
    });
    const { rerender } = render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsReader parameters={{ first: 50 }} />
        <ProjectsReader parameters={{ first: 50 }} />
      </MetabaseTestProvider>,
    );
    expect(await screen.findAllByText("Cursor c-1")).toHaveLength(2);

    rerender(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsReader parameters={{ first: 50 }} />
        <ProjectsReader parameters={{ first: 50 }} />
        <ProjectsReader parameters={{ first: 50 }} />
        <ProjectsPager />
      </MetabaseTestProvider>,
    );

    expect(await screen.findAllByText("Cursor c-1")).toHaveLength(3);
    expect(await screen.findByText("Cursors c-1")).toBeInTheDocument();
    expect(linearProjects.calls()).toEqual([{ parameters: { first: 50 } }]);
  });

  it("reads the list again on fetchNextPage after a failed refetch, with each page it holds from memory", async () => {
    let isSecondPageDown = false;
    const linearProjects = mockDataAppAction(LINEAR_PROJECTS, ({ after }) => {
      if (after === undefined) {
        return { end_cursor: "c-1", has_next_page: true };
      }
      if (isSecondPageDown) {
        throw new Error("Upstream down");
      }
      return { end_cursor: "c-2", has_next_page: false };
    });
    render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsPager />
      </MetabaseTestProvider>,
    );
    expect(await screen.findByText("Cursors c-1")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Next page" }));
    expect(await screen.findByText("Cursors c-1, c-2")).toBeInTheDocument();
    isSecondPageDown = true;
    await userEvent.click(screen.getByRole("button", { name: "Refetch" }));
    expect(
      await screen.findByText("Pager error Upstream down"),
    ).toBeInTheDocument();
    isSecondPageDown = false;

    await userEvent.click(screen.getByRole("button", { name: "Next page" }));

    await waitFor(() =>
      expect(screen.queryByText(/Pager error/)).not.toBeInTheDocument(),
    );
    expect(screen.getByText("Cursors c-1, c-2")).toBeInTheDocument();
    expect(linearProjects.calls().slice(4)).toEqual([
      { parameters: { first: 50, after: "c-1" } },
    ]);
  });

  it("reads a next page that failed again on fetchNextPage", async () => {
    let isSecondPageDown = true;
    const linearProjects = mockDataAppAction(LINEAR_PROJECTS, ({ after }) => {
      if (after === undefined) {
        return { end_cursor: "c-1", has_next_page: true };
      }
      if (isSecondPageDown) {
        throw new Error("Upstream down");
      }
      return { end_cursor: "c-2", has_next_page: false };
    });
    render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsPager />
      </MetabaseTestProvider>,
    );
    expect(await screen.findByText("Cursors c-1")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Next page" }));
    expect(
      await screen.findByText("Pager error Upstream down"),
    ).toBeInTheDocument();
    isSecondPageDown = false;

    await userEvent.click(screen.getByRole("button", { name: "Next page" }));

    expect(await screen.findByText("Cursors c-1, c-2")).toBeInTheDocument();
    expect(linearProjects.calls()).toEqual([
      { parameters: { first: 50 } },
      { parameters: { first: 50, after: "c-1" } },
      { parameters: { first: 50, after: "c-1" } },
    ]);
  });
});

describe("mockDataAppActionNoAccess", () => {
  it("makes canExecute false, so a button it gates stays disabled", async () => {
    const requestDiscount = mockDataAppActionNoAccess(REQUEST_DISCOUNT);
    render(
      <MetabaseTestProvider dataAppActions={[requestDiscount]}>
        <DiscountButton parameters={{ deal_id: 7 }} />
      </MetabaseTestProvider>,
    );

    expect(
      await screen.findByRole("button", { name: "Request" }),
    ).toBeDisabled();
    expect(requestDiscount.calls()).toEqual([]);
  });

  it("rejects a call with status 403 and no-access", async () => {
    const requestDiscount = mockDataAppActionNoAccess(REQUEST_DISCOUNT);
    render(
      <MetabaseTestProvider dataAppActions={[requestDiscount]}>
        <UncheckedDiscountButton />
      </MetabaseTestProvider>,
    );

    await userEvent.click(
      await screen.findByRole("button", { name: "Request anyway" }),
    );

    expect(await screen.findByText("403 no-access")).toBeInTheDocument();
    expect(requestDiscount.calls()).toEqual([{ parameters: { deal_id: 7 } }]);
  });

  it("lets useActionQuery read nothing", async () => {
    const linearProjects = mockDataAppActionNoAccess(LINEAR_PROJECTS);
    render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsReader parameters={{ first: 50 }} />
        <p>Rendered</p>
      </MetabaseTestProvider>,
    );
    expect(await screen.findByText("Rendered")).toBeInTheDocument();

    expect(screen.queryByText("Loading")).not.toBeInTheDocument();
    expect(screen.queryByText(/Cursor/)).not.toBeInTheDocument();
    expect(linearProjects.calls()).toEqual([]);
  });
});

describe("mockDataAppActionError with an HTTP action", () => {
  it("rejects useActionQuery with the error code, upstream status and Retry-After, and no field errors", async () => {
    const linearProjects = mockDataAppActionError(LINEAR_PROJECTS, {
      status: 429,
      message: "Too many requests",
      errorCode: "too-many-requests",
      upstreamStatus: 429,
      retryAfter: 540,
    });
    render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsReader parameters={{ first: 50 }} />
      </MetabaseTestProvider>,
    );

    expect(
      await screen.findByText(
        "Too many requests (too-many-requests, upstream 429, retry after 540 s)",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("No field errors")).toBeInTheDocument();
    expect(linearProjects.lastCall()).toEqual({ parameters: { first: 50 } });
  });
});

describe("mockDataAppActionError", () => {
  it("rejects action with mocked error and field errors", async () => {
    const refund = mockDataAppActionError(REFUND_ORDER, {
      status: 400,
      message: "Refund failed",
      errors: { status: "Status is required" },
    });

    await setup({ dataAppActions: [refund] });

    expect(await screen.findByText("Refund failed")).toBeInTheDocument();
    expect(screen.getByText("Status is required")).toBeInTheDocument();
    expect(refund.lastCall()).toEqual({ parameters: { id: 1 } });
  });

  it("rejects a data action without field errors with the empty map the server sends", async () => {
    const refund = mockDataAppActionError(REFUND_ORDER, {
      status: 400,
      message: "Other rows refer to this row so it cannot be deleted.",
    });

    await setup({ dataAppActions: [refund] });

    expect(
      await screen.findByText(
        "Other rows refer to this row so it cannot be deleted.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("Field errors {}")).toBeInTheDocument();
  });
});
