import { renderHook } from "@testing-library/react";

describe("useWebNotification", () => {
  it.each(["close", "error", "beforeunload"])(
    "does not block navigation when a notification receives %s",
    async (eventType) => {
      let notification: TestNotification | undefined;
      class TestNotification extends EventTarget {
        constructor() {
          super();
          notification = this;
        }

        close = jest.fn((): void => undefined);
      }

      const original = Object.getOwnPropertyDescriptor(window, "Notification");
      Object.defineProperty(window, "Notification", {
        configurable: true,
        value: TestNotification,
      });

      try {
        const { useWebNotification } = await import("./use-web-notification");
        const { result } = renderHook(() => useWebNotification());

        result.current.showNotification("Query finished", "Results are ready");
        expect(notification).toBeDefined();

        const beforeUnload = new Event("beforeunload", { cancelable: true });
        if (eventType !== "beforeunload") {
          notification?.dispatchEvent(new Event(eventType));
        }
        window.dispatchEvent(beforeUnload);

        expect(beforeUnload.defaultPrevented).toBe(false);
        expect(notification?.close).toHaveBeenCalledTimes(
          eventType === "beforeunload" ? 1 : 0,
        );

        const secondUnload = new Event("beforeunload", { cancelable: true });
        window.dispatchEvent(secondUnload);
        expect(secondUnload.defaultPrevented).toBe(false);
      } finally {
        document.dispatchEvent(new Event("visibilitychange"));
        if (original) {
          Object.defineProperty(window, "Notification", original);
        } else {
          Reflect.deleteProperty(window, "Notification");
        }
      }
    },
  );
});
