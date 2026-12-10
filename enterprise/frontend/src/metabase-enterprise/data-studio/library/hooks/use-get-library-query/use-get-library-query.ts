import type {
  UseGetLibraryQueryOptions,
  UseGetLibraryQueryResult,
} from "metabase/plugins/oss/library";
import { useGetLibraryCollectionQuery } from "metabase-enterprise/api";
import type {
  GetLibraryCollectionResponse,
  LibraryCollection,
} from "metabase-types/api";

const isLibrary = (
  collection: GetLibraryCollectionResponse | undefined,
): collection is LibraryCollection => !!collection && "name" in collection;

export const useGetLibraryQuery = ({
  skip = false,
}: UseGetLibraryQueryOptions = {}): UseGetLibraryQueryResult => {
  const { data, isLoading, error } = useGetLibraryCollectionQuery(undefined, {
    skip,
  });

  return {
    data: isLibrary(data) ? data : undefined,
    isLoading,
    error,
  };
};
