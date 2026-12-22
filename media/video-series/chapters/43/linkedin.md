> **DRAFT — not posted.** Owner-approved style; the coordinator publishes after the video is public. Replace `<link>` with the YouTube URL.

## EN

"Is this image really the one the project built?" — a fair question before anything goes to production.

Every EventConductor release answers it: images signed with cosign (keyless, bound to the release workflow, logged in Sigstore's transparency log), SLSA build provenance for images and jars, CycloneDX SBOMs on the GitHub Release, and GPG-signed jars on Maven Central.

In the new video I verify 2.55.0 for real: cosign verify and pinning the digest, gh attestation verify on a jar, and a Trivy scan of the SBOM without pulling the image, and the jar's checksum. Every command runs in an empty folder, exactly as shown. 1:49.

<link>

#EventConductor #SupplyChainSecurity #Sigstore #SLSA #SBOM #OpenSource

## ES

"¿Esta imagen es de verdad la que construyó el proyecto?" — una pregunta razonable antes de llevar nada a producción.

Cada release de EventConductor la responde: imágenes firmadas con cosign (sin clave, ligadas al flujo de release, registradas en el log de transparencia de Sigstore), procedencia SLSA de imágenes y jars, SBOM CycloneDX en la GitHub Release y jars firmados con GPG en Maven Central.

En el vídeo nuevo verifico la 2.55.0 de verdad: cosign verify y fijar el digest, gh attestation verify sobre un jar, y un análisis de Trivy del SBOM sin descargar la imagen, y el checksum del jar. Cada comando se ejecuta en una carpeta vacía, tal cual se ve. 1:49.

<link>

#EventConductor #CadenaDeSuministro #Sigstore #SLSA #SBOM #OpenSource
