import type { PaginationRequest, PaginationResponse } from "./pagination";
import type { UserAttributeMap } from "./user";

export type Tenant = {
  id: number;
  name: string;
  slug: string;
  member_count: number;
  is_active: boolean;
  attributes: UserAttributeMap | null;
  tenant_collection_id: number | null;
};

export type ListTenantsRequest = {
  status: "active" | "deactivated" | "all";
  /** Only the tenants whose name contains this text. */
  query?: string;
} & PaginationRequest;

export type ListTenantsResponse = {
  data: Tenant[];
} & PaginationResponse;

export type CreateTenantInput = Pick<Tenant, "name" | "slug"> & {
  attributes?: Tenant["attributes"];
};

export type UpdateTenantInput = Pick<Tenant, "id"> &
  Partial<Pick<Tenant, "name" | "is_active">>;
