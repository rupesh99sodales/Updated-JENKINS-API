import { Routes, Route } from "react-router-dom";
import MainLayout from "../layouts/MainLayout";
import ApiTestingPage from "../pages/ApiTestingPage";

export default function AppRoutes() {
  return (
    <Routes>
      <Route path="/" element={<MainLayout />}>
        <Route index element={<ApiTestingPage />} />
        <Route path="api-testing" element={<ApiTestingPage />} />
      </Route>

      {/* <Route path="*" element={<NotFoundPage />} /> */}
    </Routes>
  );
}
