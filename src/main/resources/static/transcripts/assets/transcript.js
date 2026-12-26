document.addEventListener("DOMContentLoaded", () => {
  const defaultFormatter = new Intl.DateTimeFormat(undefined, {
    dateStyle: "medium",
    timeStyle: "short",
  });
  const relativeFormatter = new Intl.RelativeTimeFormat(undefined, { numeric: "auto" });

  function formatDiscordTimestamp(date, style) {
    switch (style) {
      case "t":
        return new Intl.DateTimeFormat(undefined, { timeStyle: "short" }).format(date);
      case "T":
        return new Intl.DateTimeFormat(undefined, { timeStyle: "medium" }).format(date);
      case "d":
        return new Intl.DateTimeFormat(undefined, { dateStyle: "short" }).format(date);
      case "D":
        return new Intl.DateTimeFormat(undefined, { dateStyle: "long" }).format(date);
      case "F":
        return new Intl.DateTimeFormat(undefined, { dateStyle: "full", timeStyle: "short" }).format(date);
      case "R": {
        const diffSec = Math.round((date.getTime() - Date.now()) / 1000);
        const abs = Math.abs(diffSec);
        if (abs < 60) return relativeFormatter.format(diffSec, "second");
        if (abs < 3600) return relativeFormatter.format(Math.round(diffSec / 60), "minute");
        if (abs < 86400) return relativeFormatter.format(Math.round(diffSec / 3600), "hour");
        return relativeFormatter.format(Math.round(diffSec / 86400), "day");
      }
      case "f":
      default:
        return defaultFormatter.format(date);
    }
  }

  document.querySelectorAll("time[datetime]").forEach((el) => {
    const raw = el.getAttribute("datetime");
    if (!raw) return;
    const date = new Date(raw);
    if (Number.isNaN(date.getTime())) return;
    const style = el.getAttribute("data-style");
    el.textContent = style ? formatDiscordTimestamp(date, style) : defaultFormatter.format(date);
  });

  const hexColor = /^#[0-9a-fA-F]{6}$/;
  document.querySelectorAll(".embed[data-accent-color]").forEach((el) => {
    const color = el.getAttribute("data-accent-color");
    if (color && hexColor.test(color)) {
      el.style.borderLeftColor = color;
    }
  });

  document.querySelectorAll(".spoiler").forEach((el) => {
    el.addEventListener("click", (event) => {
      if (!el.classList.contains("revealed")) {
        event.preventDefault();
        el.classList.add("revealed");
        return;
      }
      if (event.target instanceof Element && event.target.closest("a")) {
        return;
      }
      el.classList.remove("revealed");
    });
    el.addEventListener("keydown", (event) => {
      if (event.target !== el) {
        return;
      }
      if (event.key === "Enter" || event.key === " ") {
        event.preventDefault();
        el.classList.toggle("revealed");
      }
    });
  });

  hydrateInlineMedia();

  async function hydrateInlineMedia() {
    const mediaCards = Array.from(document.querySelectorAll(".message-attachment[data-media-kind][data-attachment-id]"));
    if (mediaCards.length === 0) {
      return;
    }

    const PREVIEW_UNAVAILABLE = "Inline preview unavailable; use Download.";
    const MEDIA_SELECTORS = {
      image: "img.attachment-image",
      video: "video.attachment-video",
      audio: "audio.attachment-audio",
    };

    const showFallback = (card, message) => {
      const media = card.querySelector("img.attachment-image, video.attachment-video, audio.attachment-audio");
      if (media) {
        media.hidden = true;
      }
      const status = card.querySelector(".attachment-preview-status");
      if (status) {
        status.textContent = message;
        status.hidden = false;
      }
    };

    const basePath = window.location.pathname.replace(/\/$/, "");
    let urls;
    try {
      const response = await fetch(`${basePath}/attachments`, { credentials: "same-origin" });
      if (!response.ok) {
        mediaCards.forEach((card) => showFallback(card, PREVIEW_UNAVAILABLE));
        return;
      }
      urls = await response.json();
    } catch {
      mediaCards.forEach((card) => showFallback(card, PREVIEW_UNAVAILABLE));
      return;
    }

    mediaCards.forEach((card) => {
      const attachmentId = card.getAttribute("data-attachment-id");
      const kind = card.getAttribute("data-media-kind");
      const selector = kind ? MEDIA_SELECTORS[kind] : null;
      const signedUrl = attachmentId && urls && typeof urls[attachmentId] === "string" ? urls[attachmentId] : null;
      if (!selector || !signedUrl) {
        showFallback(card, PREVIEW_UNAVAILABLE);
        return;
      }
      const media = card.querySelector(selector);
      if (!media) {
        return;
      }
      media.addEventListener("error", () => showFallback(card, PREVIEW_UNAVAILABLE), { once: true });
      media.src = signedUrl;
      media.hidden = false;
    });
  }
});
