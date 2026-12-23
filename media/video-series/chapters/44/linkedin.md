> **DRAFT — not posted.** Owner-approved style; the coordinator publishes after the video is public. Replace `<link>` with the YouTube URL.

## EN

Three things an EventConductor engine refuses until you say otherwise:

1. Anonymous callers. No API key and no Spring Security? The API answers 401, embedded mode included.
2. Secrets in definitions. A pasted token fails at load; a ${secret:} reference resolves only from the operator's list, and a credential is bound to hosts.
3. Stored tokens. A process records who it runs for — an identity, never a token — and a step calls other services as that user through an RFC 8693 token exchange.

In the new video (2:25) the two secrets examples run for real on the released 2.55.0 runner; the rest is explained from the docs and a real definition: <link>

#EventConductor #SecureByDefault #AppSec #OAuth #Java #OpenSource

## ES

Tres cosas que un motor de EventConductor rechaza hasta que tú digas lo contrario:

1. Llamadas anónimas. ¿Sin clave de API ni Spring Security? La API responde 401, también en modo embebido.
2. Secretos en las definiciones. Un token pegado falla al cargar; una referencia ${secret:} solo se resuelve desde la lista del operador, y una credencial está ligada a hosts.
3. Tokens guardados. Un proceso guarda para quién corre — una identidad, nunca un token — y un paso llama a otros servicios como ese usuario mediante un intercambio de tokens RFC 8693.

En el vídeo nuevo (2:25), los dos ejemplos de secretos se ejecutan de verdad con el runner 2.55.0 publicado; el resto se explica con la documentación y una definición real: <link>

#EventConductor #SeguroPorDefecto #AppSec #OAuth #Java #OpenSource
