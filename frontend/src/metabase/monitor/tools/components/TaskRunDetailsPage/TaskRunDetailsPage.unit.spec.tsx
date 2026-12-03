import { useClipboard } from "@mantine/hooks";
import userEvent from "@testing-library/user-event";

import { setupTaskRunEndpoint } from "__support__/server-mocks";
import {
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { TaskRunExtended } from "metabase-types/api";
import {
  createMockTask,
  createMockTaskRunExtended,
} from "metabase-types/api/mocks";

import { TaskRunDetailsPage } from "./TaskRunDetailsPage";

jest.mock("@mantine/hooks", () => ({
  ...jest.requireActual("@mantine/hooks"),
  useClipboard: jest.fn(),
}));

// Unjustified type cast. FIXME
const mockUseClipboard = useClipboard as jest.Mock;

const PATHNAME = `${Urls.monitorTasksRuns()}/:runId`;

interface SetupOpts {
  taskRun?: TaskRunExtended;
}

const setup = ({ taskRun = createMockTaskRunExtended() }: SetupOpts = {}) => {
  setupTaskRunEndpoint(taskRun);

  return renderWithProviders(
    <>
      <Route path={PATHNAME} element={<TaskRunDetailsPage />} />
      <Route
        path={`${Urls.monitorTasksList()}/:taskId`}
        element={<div>Task details</div>}
      />
    </>,
    {
      initialRoute: Urls.monitorTaskRunDetails(taskRun.id),
      withRouter: true,
    },
  );
};

describe("TaskRunDetailsPage", () => {
  beforeEach(() => {
    mockUseClipboard.mockReturnValue({
      copy: jest.fn(),
      copied: false,
      reset: jest.fn(),
      error: null,
    });
  });

  it("should show a link back to the runs list", async () => {
    setup();

    await waitForLoaderToBeRemoved();

    expect(screen.getByRole("link", { name: /Back to Runs/ })).toHaveAttribute(
      "href",
      Urls.monitorTasksRuns(),
    );
  });

  it("opens an associated task with the keyboard", async () => {
    const task = createMockTask({ id: 7, task: "Refresh metadata" });
    const taskRun = createMockTaskRunExtended({ tasks: [task] });
    const { router } = setup({ taskRun });

    const link = await screen.findByRole("link", { name: task.task });
    link.focus();
    await userEvent.keyboard("{Enter}");

    expect(router?.location.pathname).toBe(Urls.monitorTaskDetails(task.id));
  });

  it("should display formatted datetime for started_at and ended_at", async () => {
    const taskRun = createMockTaskRunExtended({
      started_at: "2023-03-04T01:45:26.005475-08:00",
      ended_at: "2023-03-04T01:46:26.518597-08:00",
    });

    setup({ taskRun });

    await waitForLoaderToBeRemoved();

    const startedAtElement = screen.getByTestId("started-at");
    const endedAtElement = screen.getByTestId("ended-at");
    expect(startedAtElement).toHaveTextContent("March 4, 2023, 1:45 AM");
    expect(endedAtElement).toHaveTextContent("March 4, 2023, 1:46 AM");
  });

  it("should show raw ISO timestamp in tooltip on hover", async () => {
    const rawTimestamp = "2023-03-04T01:45:26.005475-08:00";
    const taskRun = createMockTaskRunExtended({
      started_at: rawTimestamp,
      ended_at: "2023-03-04T01:46:26.518597-08:00",
    });

    setup({ taskRun });

    await waitForLoaderToBeRemoved();

    const startedAtElement = screen.getByTestId("started-at");
    await userEvent.hover(startedAtElement);

    expect(await screen.findByRole("tooltip")).toHaveTextContent(rawTimestamp);
  });

  it("should copy raw ISO timestamp to clipboard when clicking copy button", async () => {
    const copyMock = jest.fn();
    mockUseClipboard.mockReturnValue({
      copy: copyMock,
      copied: false,
      reset: jest.fn(),
      error: null,
    });

    const startedAt = "2023-03-04T01:45:26.005475-08:00";
    const endedAt = "2023-03-04T01:46:26.518597-08:00";
    const taskRun = createMockTaskRunExtended({
      started_at: startedAt,
      ended_at: endedAt,
    });

    setup({ taskRun });

    await waitForLoaderToBeRemoved();

    const copyButtons = screen.getAllByRole("button", { name: "Copy" });

    await userEvent.click(copyButtons[0]);
    expect(copyMock).toHaveBeenCalledWith(startedAt);

    await userEvent.click(copyButtons[1]);
    expect(copyMock).toHaveBeenCalledWith(endedAt);
  });
});
