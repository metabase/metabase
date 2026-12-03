import userEvent from "@testing-library/user-event";

import { act, render, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";

import { useCallbackEffect } from "./use-callback-effect";

interface Props {
  callback: () => void | Promise<void>;
}

const TestComponent = ({ callback }: Props) => {
  const [isScheduled, scheduleCallback] = useCallbackEffect();

  const handleScheduleClick = () => {
    scheduleCallback(callback);
  };

  return (
    <div>
      <button onClick={handleScheduleClick}>Schedule</button>
      <div>Status: {isScheduled ? "scheduled" : "not scheduled"}</div>
    </div>
  );
};

describe("useCallbackEffect", () => {
  it("is not scheduled initially", () => {
    const callback = jest.fn();

    render(<TestComponent callback={callback} />);

    expect(screen.getByText("Status: not scheduled")).toBeInTheDocument();
  });

  it("can schedule another callback after a rejected one", async () => {
    const pending = defer<void>();
    const error = new Error("Could not finish scheduled work");
    const callback = jest
      .fn<Promise<void>, []>(() => Promise.resolve())
      .mockReturnValueOnce(pending.promise);
    const logError = jest.spyOn(console, "error").mockImplementation(() => {});

    try {
      render(<TestComponent callback={callback} />);
      const schedule = screen.getByRole("button", { name: "Schedule" });

      await userEvent.click(schedule);
      expect(screen.getByText("Status: scheduled")).toBeInTheDocument();

      await act(async () => pending.reject(error));
      expect(screen.getByText("Status: not scheduled")).toBeInTheDocument();
      expect(logError).toHaveBeenCalledWith("Scheduled callback failed", error);

      await userEvent.click(schedule);
      expect(callback).toHaveBeenCalledTimes(2);
      expect(screen.getByText("Status: not scheduled")).toBeInTheDocument();
    } finally {
      logError.mockRestore();
    }
  });

  it("schedules callback to after re-render", async () => {
    const callback = jest.fn();

    render(<TestComponent callback={callback} />);

    const clickPromise = userEvent.click(
      screen.getByRole("button", { name: "Schedule" }),
    );

    expect(callback).not.toHaveBeenCalled();
    await screen.findByText("Status: scheduled");

    await clickPromise;

    expect(screen.getByText("Status: not scheduled")).toBeInTheDocument();
    expect(callback).toHaveBeenCalledTimes(1);
  });
});
