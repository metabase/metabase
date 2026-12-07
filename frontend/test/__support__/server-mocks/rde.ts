import fetchMock from "fetch-mock";

import type {
  RdeConnectionSummary,
  RdeConnectionTicket,
} from "metabase-enterprise/api/rde";

export function setupRdeSummaryEndpoint(
  summary: RdeConnectionSummary | (() => RdeConnectionSummary),
) {
  fetchMock.get("path:/api/ee/rde/summary", summary);
}

export function setupRdeTicketEndpoint(ticket: RdeConnectionTicket) {
  fetchMock.post("path:/api/ee/rde/ticket", ticket);
}
