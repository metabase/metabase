import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import {
  type PropsWithChildren,
  Suspense,
  useState,
  useTransition,
} from "react";

import { fireEvent, screen, waitFor } from "__support__/ui";
import { MockDashboardContext } from "metabase/dashboard/context/mock-context";
import { defer } from "metabase/utils/promise";
import type { Dashboard } from "metabase-types/api";

import { dashcard, setup, user } from "./setup";

describe("DashboardSubscriptionsSidebar", () => {
  it("preserves an attachment when editing while a dashboard update is suspended", async () => {
    const dashboardUpdate = defer<void>();
    function PendingDashboardUpdate(): never {
      throw dashboardUpdate.promise;
    }

    function DashboardWrapper({
      dashboard,
      children,
    }: PropsWithChildren<{ dashboard: Dashboard }>) {
      const [isSwitching, setIsSwitching] = useState(false);
      const [isPending, startTransition] = useTransition();
      return (
        <>
          <button onClick={() => startTransition(() => setIsSwitching(true))}>
            Switch dashboard tab
          </button>
          {isPending && <span>Tab update pending</span>}
          <Suspense fallback={<span>Loading tab</span>}>
            <MockDashboardContext
              dashboard={
                isSwitching ? { ...dashboard, dashcards: [] } : dashboard
              }
            >
              {children}
              {isSwitching && <PendingDashboardUpdate />}
            </MockDashboardContext>
          </Suspense>
        </>
      );
    }

    setup({ isAdmin: true, DashboardWrapper });
    await userEvent.click(await screen.findByText("Email it"));
    await userEvent.click(
      screen.getByPlaceholderText("Enter user names or email addresses"),
    );
    await userEvent.click(
      await screen.findByText(`${user.first_name} ${user.last_name}`),
    );
    await userEvent.keyboard("{Escape}");
    await userEvent.click(await screen.findByLabelText("Attach results"));
    await userEvent.click(await screen.findByLabelText("Questions to attach"));

    await userEvent.click(
      screen.getByRole("button", { name: "Switch dashboard tab" }),
    );
    expect(screen.getByText("Tab update pending")).toBeInTheDocument();
    expect(screen.getByLabelText("Questions to attach")).toBeChecked();

    const skipIfEmpty = screen.getByLabelText(
      "Don't send if there aren't results",
    );
    fireEvent.click(skipIfEmpty);

    expect(skipIfEmpty).toBeChecked();
    await userEvent.click(screen.getByRole("button", { name: "Done" }));
    await waitFor(() =>
      expect(
        fetchMock.callHistory.called("path:/api/pulse", { method: "POST" }),
      ).toBe(true),
    );
    const payload: unknown = await fetchMock.callHistory
      .lastCall("path:/api/pulse", { method: "POST" })
      ?.request?.json();
    expect(payload).toMatchObject({
      skip_if_empty: true,
      cards: [{ dashboard_card_id: dashcard.id, include_csv: true }],
    });
  });
});
