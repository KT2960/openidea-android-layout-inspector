import React, { useCallback, useEffect, useState } from "react";
import type { PropsResult, Snapshot } from "./types.ts";
import { openideaApi } from "./bridge.ts";
import { parseSnapshotText, serializeSnapshotFile, SNAPSHOT_FILTERS } from "./snapshotFile.ts";
import { SnapshotView } from "./SnapshotView.tsx";

interface Loaded {
  snapshot: Snapshot;
  properties: Record<string, PropsResult>;
  fileName: string;
}

export function SnapshotEditor() {
  const [loaded, setLoaded] = useState<Loaded | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState("");

  const applyText = useCallback((text: string, name: string) => {
    try {
      const p = parseSnapshotText(text);
      setLoaded({ snapshot: p.snapshot, properties: p.properties, fileName: name });
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    }
  }, []);

  useEffect(() => {
    let alive = true;
    const api = openideaApi();
    if (!api?.document) {
      setError("This page must be opened as a .oialayout custom editor inside OpenIDEA.");
      return;
    }
    api.document.get().then((doc) => {
      if (!alive) return;
      applyText(doc.text, doc.name || "snapshot.oialayout");
    }).catch((e) => { if (alive) setError(e instanceof Error ? e.message : String(e)); });
    api.document.onChange?.((d) => {
      try {
        const p = parseSnapshotText(d.text);
        setLoaded((prev) => ({ snapshot: p.snapshot, properties: p.properties, fileName: prev?.fileName || "snapshot.oialayout" }));
        setError(null);
      } catch (err) {
        setError(err instanceof Error ? err.message : String(err));
      }
    });
    return () => { alive = false; };
  }, [applyText]);

  const onSaveAs = useCallback(async () => {
    const api = openideaApi();
    if (!api?.saveFile || !loaded) return;
    try {
      const chosen = await api.saveFile({
        name: loaded.fileName,
        data: serializeSnapshotFile(loaded.snapshot, loaded.properties),
        filters: SNAPSHOT_FILTERS,
      });
      setNotice(chosen ? "Saved copy to " + chosen : "");
    } catch (e) {
      setNotice(e instanceof Error ? e.message : String(e));
    }
  }, [loaded]);

  if (error) {
    return (
      <div className="li-root">
        <div className="runtime-setup">
          <div className="runtime-card">
            <div className="runtime-title">Cannot open layout snapshot</div>
            <p className="runtime-desc">{error}</p>
            <p className="runtime-desc muted">Expected a .oialayout file exported from the Layout Inspector tool window. To inspect raw contents, use Open With → Text.</p>
          </div>
        </div>
      </div>
    );
  }
  if (!loaded) {
    return <div className="li-root"><div className="runtime-setup"><div className="empty-hint">Loading layout snapshot…</div></div></div>;
  }
  return (
    <div className="li-root">
      <SnapshotView
        snapshot={loaded.snapshot}
        properties={loaded.properties}
        fileName={loaded.fileName}
        subtitle={(notice ? notice + " · " : "") + (loaded.snapshot.packageName || "Snapshot") + " · " + loaded.snapshot.nodeCount + " views"}
        onSaveAs={() => void onSaveAs()}
      />
    </div>
  );
}