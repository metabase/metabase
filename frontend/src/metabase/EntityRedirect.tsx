import { useEffect, useMemo } from "react";

import { NotFound } from "metabase/common/components/ErrorPages";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { type DispatchFn, useDispatch } from "metabase/redux";
import { setErrorPage } from "metabase/redux/app";
import { useLocation, useNavigate, useParams } from "metabase/router";
import {
  type BaseEntityId,
  isBaseEntityID,
} from "metabase-types/api/entity-id";

export type EntityQueryResult<Entity> = {
  data?: Entity;
  error?: unknown;
};

export type SearchAndHash = {
  search: string;
  hash: string;
};

type EntityRedirectProps<Entity> = {
  /**
   * Requests the entity, or joins a request for it already on its way, and returns the entity or the error once that request is answered.
   * It must not return a copy or an error that the cache kept from an earlier visit.
   */
  useEntityQuery: (entityId: BaseEntityId) => EntityQueryResult<Entity>;
  /**
   * Returns the entity's regular path, without a query string or a hash.
   * Returns undefined when the entity lacks what its path needs; the redirect then shows the not found page.
   */
  getUrl: (entity: Entity) => string | undefined;
  /**
   * Tells whether the entity's page has the sub-path that follows the entity ID in the address.
   * The sub-path is kept when this is omitted.
   */
  keepsSubPath?: (entity: Entity) => boolean;
  /**
   * Returns the query string and the hash to open the entity's URL with, given the ones in the address.
   * Returning undefined shows the not found page.
   * The ones in the address are kept when this is omitted.
   */
  getSearchAndHash?: (
    entity: Entity,
    searchAndHash: SearchAndHash,
  ) => SearchAndHash | undefined;
  /** Leaves the entity for the page the redirect opens, so that the page does not load it again. */
  handOver?: (entity: Entity, dispatch: DispatchFn) => void;
};

type LoadAndRedirectProps<Entity> = EntityRedirectProps<Entity> & {
  entityId: BaseEntityId;
  /** What follows the entity ID in the address, written as it is there. */
  subPath: string;
};

function LoadAndRedirect<Entity>({
  entityId,
  subPath,
  useEntityQuery,
  getUrl,
  keepsSubPath,
  getSearchAndHash,
  handOver,
}: LoadAndRedirectProps<Entity>) {
  const dispatch = useDispatch();
  const navigate = useNavigate();
  const { search, hash } = useLocation();
  const { data: entity, error } = useEntityQuery(entityId);
  const entityUrl = useMemo(
    () => (entity === undefined ? undefined : getUrl(entity)),
    [entity, getUrl],
  );
  const searchAndHash = useMemo(() => {
    if (entity === undefined || getSearchAndHash === undefined) {
      return { search, hash };
    }
    return getSearchAndHash(entity, { search, hash });
  }, [entity, getSearchAndHash, hash, search]);

  const isNotFound =
    entity !== undefined &&
    (entityUrl === undefined || searchAndHash === undefined);

  useEffect(() => {
    if (
      entity === undefined ||
      entityUrl === undefined ||
      searchAndHash === undefined
    ) {
      return;
    }
    const hasSubPath = keepsSubPath?.(entity) ?? true;
    const pathname = hasSubPath ? `${entityUrl}${subPath}` : entityUrl;
    handOver?.(entity, dispatch);
    navigate({ pathname, ...searchAndHash }, { replace: true });
  }, [
    dispatch,
    entity,
    entityUrl,
    handOver,
    keepsSubPath,
    navigate,
    searchAndHash,
    subPath,
  ]);

  useEffect(() => {
    if (error) {
      dispatch(setErrorPage(error));
    }
  }, [dispatch, error]);

  if (isNotFound) {
    return <NotFound />;
  }

  return <LoadingAndErrorWrapper loading />;
}

// Captures what follows the third segment, the entity ID, in the path of an entity ID route.
const SUB_PATH_REGEX = /^\/[^/]+\/[^/]+\/[^/]+(.*)$/;

function EntityRedirect<Entity>(props: EntityRedirectProps<Entity>) {
  const { entityId } = useParams();
  const { pathname, search, hash } = useLocation();
  // The route parameter for the rest of the path is decoded, so the rest is cut from the address itself.
  // The address can encode any character of the route and of the entity ID, so the rest is cut by position.
  const subPathMatch = pathname.match(SUB_PATH_REGEX);

  if (!isBaseEntityID(entityId) || !subPathMatch) {
    return <NotFound />;
  }
  const [, subPath] = subPathMatch;

  // Every entity route renders this component, and the key gives each address a loader of its own.
  return (
    <LoadAndRedirect
      {...props}
      key={`${pathname}${search}${hash}`}
      entityId={entityId}
      subPath={subPath}
    />
  );
}

/**
 * Route element that loads an entity by the entity ID in the URL, then replaces the address with the entity's regular URL.
 * A sub-path after the entity ID, the query string and the hash carry over, unless `keepsSubPath` or `getSearchAndHash` changes them.
 * It shows the not found page when the `:entityId` part of the address is not an entity ID.
 */
export function createEntityRedirect<Entity>(
  config: EntityRedirectProps<Entity>,
) {
  return <EntityRedirect {...config} />;
}
