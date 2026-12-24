import { act } from "@testing-library/react";
import fetchMock from "fetch-mock";

import {
  setupAcknowledgeAdvisoriesEndpoint,
  setupAcknowledgeAdvisoryEndpoint,
  setupSecurityAdvisoriesEndpoint,
  setupSyncSecurityAdvisoriesEndpoint,
} from "__support__/server-mocks";
import { renderHookWithProviders, waitFor } from "__support__/ui";
import {
  createAdvisory,
  createMockAcknowledgeAdvisoryResponse,
} from "metabase-types/api/mocks/security-center";

import {
  useAcknowledgeAdvisoriesMutation,
  useAcknowledgeAdvisoryMutation,
  useListSecurityAdvisoriesQuery,
  useSyncSecurityAdvisoriesMutation,
} from "./api";

const LIST_URL = "path:/api/ee/security-center/advisories";
const advisory = createAdvisory({ advisory_id: "SA-001" });

function mockRefreshedAdvisories() {
  setupSecurityAdvisoriesEndpoint([], {
    last_checked_at: "2026-09-10T00:00:00Z",
    last_sync_attempted_at: "2026-09-10T00:00:00Z",
    last_sync_error: null,
  });
}

describe("security-center cache invalidation", () => {
  beforeEach(() => {
    setupSecurityAdvisoriesEndpoint([advisory], {
      last_checked_at: null,
      last_sync_attempted_at: null,
      last_sync_error: null,
    });
  });

  it("should refresh the subscribed list after acknowledging an advisory", async () => {
    setupAcknowledgeAdvisoryEndpoint(
      "SA-001",
      createMockAcknowledgeAdvisoryResponse({ advisory_id: "SA-001" }),
    );
    const { result } = renderHookWithProviders(() => {
      const query = useListSecurityAdvisoriesQuery();
      const [acknowledge] = useAcknowledgeAdvisoryMutation();
      return { query, acknowledge };
    }, {});

    await waitFor(() => {
      expect(result.current.query.data?.advisories).toEqual([advisory]);
    });
    mockRefreshedAdvisories();

    await act(async () => {
      await result.current.acknowledge("SA-001").unwrap();
    });

    await waitFor(() => {
      expect(result.current.query.data?.advisories).toEqual([]);
    });
    expect(fetchMock.callHistory.calls(LIST_URL)).toHaveLength(2);
  });

  it("should refresh the subscribed list after acknowledging advisories in bulk", async () => {
    setupAcknowledgeAdvisoriesEndpoint([
      createMockAcknowledgeAdvisoryResponse({ advisory_id: "SA-001" }),
    ]);
    const { result } = renderHookWithProviders(() => {
      const query = useListSecurityAdvisoriesQuery();
      const [acknowledgeAll] = useAcknowledgeAdvisoriesMutation();
      return { query, acknowledgeAll };
    }, {});

    await waitFor(() => {
      expect(result.current.query.data?.advisories).toEqual([advisory]);
    });
    mockRefreshedAdvisories();

    await act(async () => {
      await result.current.acknowledgeAll(["SA-001"]).unwrap();
    });

    await waitFor(() => {
      expect(result.current.query.data?.advisories).toEqual([]);
    });
    expect(fetchMock.callHistory.calls(LIST_URL)).toHaveLength(2);
  });

  it("should refresh the subscribed list after syncing advisories", async () => {
    setupSyncSecurityAdvisoriesEndpoint();
    const { result } = renderHookWithProviders(() => {
      const query = useListSecurityAdvisoriesQuery();
      const [sync] = useSyncSecurityAdvisoriesMutation();
      return { query, sync };
    }, {});

    await waitFor(() => {
      expect(result.current.query.data?.advisories).toEqual([advisory]);
    });
    mockRefreshedAdvisories();

    await act(async () => {
      await result.current.sync().unwrap();
    });

    await waitFor(() => {
      expect(result.current.query.data?.advisories).toEqual([]);
    });
    expect(fetchMock.callHistory.calls(LIST_URL)).toHaveLength(2);
  });
});
