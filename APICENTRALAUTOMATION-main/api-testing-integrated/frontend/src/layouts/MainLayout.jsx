import { useEffect } from "react";
import { NavLink, Outlet, useLocation } from "react-router-dom";
import logo from "../assets/sodales-Logos_White.png";
import "../styles/global.css";

const PAGE_NAMES = {
  "/": "API Automation",
  "/api-testing": "API Automation",
};

export default function MainLayout() {
  // const location = useLocation();
  // useEffect(() => {
  //   initUiMetrics();
  // }, []);
  // useEffect(() => {
  //   trackPageView(
  //     PAGE_NAMES[location.pathname] || location.pathname,
  //     location.pathname,
  //   );
  // }, [location.pathname]);
  return (
    <div className="appShell">
      <div className="navbar">
        <div className="nav-left">
          <div className="header">
            <img src={logo} alt="Logo" className="logo" />
          </div>
          <span className="nav-title">QA Utilities For Testing </span>
        </div>

        <nav className="nav-right">
          <NavLink
            to="/api-testing"
            className={({ isActive }) =>
              `navTab ${isActive ? "navTabActive" : ""}`
            }
          >
            API Automation
          </NavLink>
        </nav>
      </div>

      <main className="mainContent">
        <Outlet />
      </main>

      <footer className="footer">
        © {new Date().getFullYear()} Sodales Solutions. All Rights Reserved.
      </footer>
    </div>
  );
}
