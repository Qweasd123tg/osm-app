//! Compile shared glyphs, list controls and the route timeline once for every scene.
slint::slint! {
    #[edition = "1.19"]
    export { Dock } from "dock.slint";
    export { Material, MaterialColors } from "material.slint";
    export { MenuPanel, MenuEntry } from "menu.slint";
    export { OfflineScene, OfflineRow, OfflineGroup, OfflineButton } from "offline.slint";
    export { RouteOptions, RouteOption, RouteRide } from "options.slint";
    export { Places, PlaceRow, PlaceChip } from "places.slint";
    export { BookmarkEditor, ColorSwatch } from "places_editor.slint";
    export { WatchPickerPanel, WatchPickerRow } from "watch_picker.slint";
    export { LinePanel, LineDirection, LineStop } from "line.slint";
    export { GuidePanel } from "guide.slint";
    export { WindPanel, WindHour, WindLevel } from "wind.slint";
    export { PopupPanel, PopupEntry } from "popup.slint";
    export { PointPanel } from "point.slint";
    export { SheetScene, SheetRow } from "sheet.slint";
    export { TransitPanel, TransitEntry, TransitChip } from "transport.slint";
    export { TripScene } from "trip.slint";
    export { Surface, Stage } from "components.slint";
}
