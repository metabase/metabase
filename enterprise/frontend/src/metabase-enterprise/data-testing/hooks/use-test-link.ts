import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";

export function useTestLink() {
  const navigate = useNavigate();
  return (url: string) => ({
    href: Urls.getSubpathSafeUrl(url),
    onNavigate: () => navigate(url),
  });
}
