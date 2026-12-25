import type { PluginClientContext, PluginSidebarItemProps } from "@getpaseo/plugin/client";
import { SidebarRow } from "@getpaseo/plugin/client/ui";
import { createRinglyScreen } from "./client/ringly-screen";
import { RinglySettingsScreen } from "./client/settings-screen";

function RinglySidebarItem({ currentScreen, openScreen }: PluginSidebarItemProps) {
  return (
    <SidebarRow
      icon="Radio"
      active={currentScreen?.screenId === "ringly"}
      onPress={() => openScreen({ screenId: "ringly" })}
    />
  );
}

export default function contribute(client: PluginClientContext) {
  const RinglyScreen = createRinglyScreen((source) => client.playAudio(source));
  const stopScreen = client.addScreen({
    id: "ringly",
    title: "Ringly",
    Component: RinglyScreen,
  });
  const stopSidebar = client.addSidebarHeaderItem({
    id: "ringly",
    title: "Ringly",
    Component: RinglySidebarItem,
  });
  const stopSettings = client.addSettingsScreen({
    id: "ringly",
    title: "Ringly",
    icon: "Radio",
    Component: RinglySettingsScreen,
  });
  const stopCmd = client.addCommandCenterItem({
    id: "open-ringly",
    title: "Open Ringly",
    icon: "Radio",
    context: "global",
    onSelect({ openScreen }) {
      openScreen({ screenId: "ringly" });
    },
  });
  return () => {
    stopCmd();
    stopSettings();
    stopSidebar();
    stopScreen();
  };
}
