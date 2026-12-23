import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { useDataAppAction } from "embedding-sdk-package/hooks/public/use-action";
import { defineAction } from "embedding-sdk-package/hooks/public/use-action/define-action";
import type { ActionParametersFromDefinition } from "embedding-sdk-package/hooks/public/use-action/types";
import {
  type MetabaseTestOptions,
  MetabaseTestProvider,
} from "embedding-sdk-package/testing/components/MetabaseTestProvider";

import { mockDataAppAction, mockDataAppActionError } from "./data-app-actions";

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
});
