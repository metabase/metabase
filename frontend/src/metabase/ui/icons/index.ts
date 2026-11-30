import type { IconComponent } from "../components/icons/Icon/StaticIcon";
import ChevronDown from "../components/icons/Icon/icons/chevrondown.svg?component";
import ChevronLeft from "../components/icons/Icon/icons/chevronleft.svg?component";
import Close from "../components/icons/Icon/icons/close.svg?component";
import Info from "../components/icons/Icon/icons/info.svg?component";

export {
  type IconComponent,
  StaticIcon,
} from "../components/icons/Icon/StaticIcon";

export const ChevronDownIcon: IconComponent = ChevronDown;
export const ChevronLeftIcon: IconComponent = ChevronLeft;
export const CloseIcon: IconComponent = Close;
export const InfoIcon: IconComponent = Info;
