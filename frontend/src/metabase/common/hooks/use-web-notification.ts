import { useCallback } from "react";

import favicon32Image from "assets/img/favicon-32x32.png";

const hasNotificationAPI = "Notification" in window;

export function useWebNotification() {
  const requestPermission = useCallback(async () => {
    if (!hasNotificationAPI) {
      return "denied";
    }
    const permission = await Notification.requestPermission();
    return permission;
  }, []);

  const showNotification = useCallback((title: string, body: string) => {
    if (!hasNotificationAPI) {
      return;
    }

    const notification = new Notification(title, {
      body,
      icon: favicon32Image,
    });

    const focusWindow = (event: Event) => {
      event.preventDefault();
      window.focus();
    };

    const cleanup = () => {
      window.removeEventListener("beforeunload", closeNotification);
      document.removeEventListener("visibilitychange", closeNotification);
      notification.removeEventListener("close", cleanup);
      notification.removeEventListener("error", cleanup);
      notification.removeEventListener("click", focusWindow);
    };

    const closeNotification = () => {
      cleanup();
      notification.close();
    };

    notification.addEventListener("click", focusWindow);
    notification.addEventListener("close", cleanup);
    notification.addEventListener("error", cleanup);
    window.addEventListener("beforeunload", closeNotification);
    document.addEventListener("visibilitychange", closeNotification);
  }, []);

  return { requestPermission, showNotification };
}
