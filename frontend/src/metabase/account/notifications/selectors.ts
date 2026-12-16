export const getAlertId = (rawAlertId: unknown): number | null => {
  if (rawAlertId && typeof rawAlertId === "string") {
    return parseInt(rawAlertId, 10);
  }

  return null;
};
