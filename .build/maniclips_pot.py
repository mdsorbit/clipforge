"""ManiClips on-device PO Token provider for yt-dlp.

Routes yt-dlp's PO Token requests to the ManiClips localhost minter service
(an HTTP server the Android app runs on 127.0.0.1).

Clean-room implementation written against yt-dlp 2025.11.12's PO Token
Provider Framework (yt_dlp.extractor.youtube.pot.provider).

Extractor args wiring:
    --extractor-args "youtubepot-maniclips:base_url=http://127.0.0.1:PORT"
"""

from __future__ import annotations

import json
import time
import urllib.parse

from yt_dlp.extractor.youtube.pot.provider import (
    PoTokenContext,
    PoTokenProvider,
    PoTokenProviderError,
    PoTokenRequest,
    PoTokenResponse,
    register_provider,
)
from yt_dlp.networking import Request
from yt_dlp.utils import traverse_obj


@register_provider
class ManiClipsPTP(PoTokenProvider):
    """PO Token provider backed by the ManiClips on-device minter.

    PROVIDER_KEY is "ManiClips" (class name minus the "PTP" suffix), so the
    extractor-args section for this provider is "youtubepot-maniclips".
    """

    _SUPPORTED_CONTEXTS = (PoTokenContext.GVS, PoTokenContext.PLAYER)
    _SUPPORTED_CLIENTS = None  # serve any innertube client

    def is_available(self):
        # Cheap check, no network: we are usable when the app passed us the
        # localhost minter's base URL via extractor args.
        return bool(self._configuration_arg('base_url'))

    def _real_request_pot(self, request: PoTokenRequest) -> PoTokenResponse:
        base_url = self._configuration_arg('base_url')[0].rstrip('/')
        client_name = traverse_obj(request.innertube_context, ('client', 'clientName')) or ''
        params = {
            'context': request.context.value,
            'client': client_name,
            'video_id': request.video_id or '',
            'visitor_data': request.visitor_data or '',
        }
        url = f'{base_url}/pot?{urllib.parse.urlencode(params)}'
        try:
            response = self._request_webpage(
                Request(url, proxies={'all': None}, extensions={'timeout': 15}),
                note=False,
            )
            payload = json.loads(response.read().decode('utf-8'))
            token = payload.get('po_token')
            if not token:
                raise PoTokenProviderError('minter returned an empty po_token')
            expires_in = int(payload.get('expires_in', 3600))
        except PoTokenProviderError:
            raise
        except Exception as e:
            raise PoTokenProviderError(f'ManiClips minter request failed: {e}')
        return PoTokenResponse(
            po_token=token,
            expires_at=int(time.time()) + expires_in,
        )
