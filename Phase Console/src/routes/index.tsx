import { createFileRoute } from "@tanstack/react-router";
import * as React from "react";
import { Sidebar } from "../components/console/Sidebar";
import { DocumentsView } from "../components/console/DocumentsView";
import { SchemaView } from "../components/console/SchemaView";
import { GraphView } from "../components/console/GraphView";
import { IndexesView } from "../components/console/IndexesView";
import { CommandConsole } from "../components/console/CommandConsole";
import { SettingsDialog } from "../components/console/SettingsDialog";
import { FlowchartView } from "../components/console/FlowchartView";
import {
  Tabs,
  TabsList,
  TabsTrigger,
  TabsContent,
} from "../components/ui/tabs";
import { Database, FileText, ScanSearch, ListTree, Terminal, Waypoints, TrendingUpDown, GitBranch } from "lucide-react";

export const Route = createFileRoute("/")({
  component: Index,
});

function Index() {
  const [global, setGlobal] = React.useState<string | null>(null);
  const [settingsOpen, setSettingsOpen] = React.useState(false);
  const [tab, setTab] = React.useState("documents");

  return (
    <div className="flex h-screen w-screen overflow-hidden bg-background text-foreground">
      <Sidebar
        selected={global}
        onSelect={setGlobal}
        onOpenSettings={() => setSettingsOpen(true)}
      />

      <main className="flex min-w-0 flex-1 flex-col">
        <Tabs
          value={tab}
          onValueChange={setTab}
          className="flex min-h-0 flex-1 flex-col gap-0"
        >
          <div className="flex items-center gap-3 border-b border-border bg-card/40 px-4 py-2.5">
            <div className="flex min-w-0 items-center gap-2">
              <Database className="size-4 text-primary" />
              {global ? (
                <>
                  <h1 className="text-sm font-semibold">
                    <span className="text-syntax-dml">^</span>
                    <span className="font-mono">{global}</span>
                  </h1>
                </>
              ) : (
                <h1 className="text-sm text-muted-foreground">
                  Select a global to begin
                </h1>
              )}
            </div>
            <TabsList className="ml-auto">
              <TabsTrigger value="documents" disabled={!global}>
                <FileText className="size-3.5" />
                <span className="ml-1">Documents</span>
              </TabsTrigger>
              <TabsTrigger value="structure" disabled={!global}>
                <ScanSearch className="size-3.5" />
                <span className="ml-1">Structure</span>
              </TabsTrigger>
              <TabsTrigger value="graph">
                <Waypoints className="size-3.5" />
                <span className="ml-1">Graph</span>
              </TabsTrigger>
              <TabsTrigger value="indexes">
                <ListTree className="size-3.5" />
                <span className="ml-1">Indexes</span>
              </TabsTrigger>
              <TabsTrigger value="flow">
                <GitBranch className="size-3.5"/>
                <span className="ml-1">Builder</span>
              </TabsTrigger>
              <TabsTrigger value="command">
                <Terminal className="size-3.5" />
                <span className="ml-1">Command</span>
              </TabsTrigger>
            </TabsList>
          </div>

          <div className="min-h-0 flex-1">
            <TabsContent
              value="documents"
              className="m-0 h-full data-[state=inactive]:hidden"
              forceMount
            >
              {global ? (
                <DocumentsView global={global} />
              ) : (
                <EmptyState />
              )}
            </TabsContent>
            <TabsContent
              value="graph"
              className="m-0 h-full data-[state=inactive]:hidden"
              forceMount
            >
              <GraphView />
            </TabsContent>
            <TabsContent
              value="structure"
              className="m-0 h-full data-[state=inactive]:hidden"
              forceMount
            >
              {global ? <SchemaView global={global} /> : <EmptyState />}
            </TabsContent>
            <TabsContent
              value="indexes"
              className="m-0 h-full data-[state=inactive]:hidden"
              forceMount
            >
              <IndexesView activeGlobal={global} />
            </TabsContent>
            <TabsContent
              value="flow"
              className="m-0 h-full data-[state=inactive]:hidden"
              forceMount
            >
              <FlowchartView />
            </TabsContent>
            <TabsContent
              value="command"
              className="m-0 h-full data-[state=inactive]:hidden"
              forceMount
            >
              <CommandConsole />
            </TabsContent>
          </div>
        </Tabs>
      </main>

      <SettingsDialog open={settingsOpen} onOpenChange={setSettingsOpen} />
    </div>
  );
}

function EmptyState() {
  return (
    <div className="grid h-full place-items-center p-8">
      <div className="max-w-sm text-center">
        <Database className="mx-auto mb-3 size-10 text-muted-foreground/60" />
        <div className="text-sm font-medium">No global selected</div>
        <p className="mt-1 text-xs text-muted-foreground">
          Pick a global from the sidebar to browse its documents, analyze
          its schema, or drop into the command console.
        </p>
      </div>
    </div>
  );
}
