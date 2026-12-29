import React from "react";
import { createRoot } from "react-dom/client";
import { SnapshotEditor } from "./SnapshotEditor.tsx";
import "./styles.css";

const container = document.getElementById("root");
if (container) {
  createRoot(container).render(<SnapshotEditor />);
}
