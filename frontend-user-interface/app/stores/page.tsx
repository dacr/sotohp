"use client";

// The stores are managed in the settings now : former links lead there.
import { useRouter } from "next/navigation";
import { useEffect } from "react";

export default function StoresRedirect() {
  const router = useRouter();
  useEffect(() => router.replace("/settings/#stores"), [router]);
  return null;
}
