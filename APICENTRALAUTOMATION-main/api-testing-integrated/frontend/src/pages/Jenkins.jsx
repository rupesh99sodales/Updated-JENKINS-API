import React from "react";

export default function Jenkins() {
  return (
    <div
      style={{
        width: "100%",
        height: "100%",
        overflow: "hidden",
      }}
    >
      <iframe
        src="http://localhost:3003"
        title="Jenkins"
        style={{
          width: "100%",
          padding: "24px",
          height: "calc(100vh - 120px)",
          maxWidth: "100%",
          border: "none",
          display: "block",
          margin: "160px auto 20px auto",
        }}
      />
    </div>
  );
}
