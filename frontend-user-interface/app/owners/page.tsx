"use client";

// The owners are managed in the settings now : former links lead there.
import { useRouter } from "next/navigation";
import { useEffect } from "react";

export default function OwnersRedirect() {
  const router = useRouter();
  useEffect(() => router.replace("/settings/#owners"), [router]);
  return null;
}
