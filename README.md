# Hipatia

**Hipatia** es una aplicación Android gratuita y de código abierto para disfrutar de la lectura compartida: organiza tu club de lectura en tiempo real, gestiona tu biblioteca personal y lee libros en formato **EPUB** y **PDF** desde un lector integrado.

- **Versión actual:** `0.1.5-beta`
- **Requisitos:** Android 8.1 o superior

> **Beta privada:** Hipatia se encuentra actualmente en fase de **Beta privada**. Tras crear tu cuenta o iniciar sesión, la aplicación te mostrará una pantalla para pulsar **«Solicitar acceso»**; en cuanto tu solicitud sea aprobada, entrarás automáticamente.

---

## Descarga e instalación

En la sección de **Releases** encontrarás varios archivos APK según el procesador de tu dispositivo. Si no sabes cuál elegir, descarga la versión **universal**.

| Archivo APK | ¿Para qué dispositivo es? |
| :--- | :--- |
| **`universal`** | **Recomendado si tienes dudas.** Funciona en cualquier teléfono o tablet Android compatible. |
| **`arm64-v8a`** | La mayoría de móviles y tablets Android modernos (64 bits). Es más ligero que el universal. |
| **`armeabi-v7a`** | Móviles Android más antiguos (32 bits). |
| **`x86_64`** | Emuladores de PC y tablets o dispositivos con procesador Intel/AMD de 64 bits. |
| **`x86`** | Emuladores o dispositivos antiguos con procesador Intel/AMD de 32 bits. |

> **Nota de instalación y actualizaciones:** Al instalar una aplicación descargada fuera de Google Play, Android te pedirá activar la opción *«Permitir instalar aplicaciones desconocidas»* para tu navegador o gestor de archivos. Una vez instalada, Hipatia comprobará automáticamente al abrirse si existe una nueva versión en GitHub Releases para descargarla e instalarla desde la propia app.

---

## Primeros pasos

### 1. Crear una cuenta o iniciar sesión
Al abrir Hipatia por primera vez podrás elegir entre:
- **Entrar con Google:** inicia sesión con tu cuenta de Google en un toque. Si es tu primera vez, solo tendrás que confirmar tu nombre y elegir un alias único (`@usuario`).
- **Correo electrónico y contraseña:** regístrate indicando tu nombre, un alias único (de 3 a 20 caracteres, sin espacios), tu correo y una contraseña. Si ya tienes cuenta, inicia sesión directamente o utiliza la opción de recuperación de contraseña si la olvidas.

### 2. Solicitar acceso a la Beta privada
Si tu cuenta aún no está autorizada, verás la pantalla de **Beta privada**: pulsa **«Solicitar acceso»** y espera a que tu solicitud sea aprobada. La aplicación se desbloqueará automáticamente en cuanto quede aprobada.

### 3. Unirse a un club o crear uno nuevo
Tras iniciar sesión puedes empezar tu experiencia en comunidad o explorar la app por tu cuenta:
- **Unirme con código:** introduce el código de invitación privado que te haya compartido la persona que administra el club (por ejemplo, `CLUB-ABC123`). Entrarás automáticamente con rol de **Miembro**.
- **Crear un club:** elige un nombre y una descripción opcional. Hipatia generará un código de invitación privado que podrás compartir con tu grupo, y pasarás a ser **Administrador** del club (pudiendo nombrar **Supervisores** o traspasar la administración más adelante).
- **Explorar sin club:** puedes omitir este paso y usar Hipatia como tu biblioteca y lector personal. Más adelante podrás unirte a uno o varios clubes desde el selector superior.

---

## Qué puedes hacer en Hipatia

### Club de lectura, muro y calendario
- **Inicio:** consulta el libro actual del club, comparte tu progreso de lectura y accede a la encuesta activa.
- **Encuestas para elegir el próximo libro:**
  - Puedes proponer hasta **2 libros** en cada encuesta abierta.
  - Dispones de **2 votos por persona**, con un **máximo de 1 voto en tus propias propuestas** (si propones un libro, solo puedes darle uno de tus votos; el segundo voto debe ir a otra propuesta).
- **Muro del Club:** publica reflexiones, reseñas o citas de lo que estás leyendo, comenta las publicaciones de tus compañeros y marca las que te gusten.
- **Calendario:** consulta las fechas de reuniones, lecturas y cierres de encuestas del club, con recordatorios locales configurables.

### Biblioteca personal, listas y Mistbook
- **Tu colección:** añade libros importando tus propios archivos **EPUB** o **PDF** desde el móvil o descargándolos desde el catálogo integrado.
- **Valoraciones y estado:** puntúa tus lecturas (con medias estrellas, de `0,5` a `5`) y registra tu progreso.
- **Listas personalizadas:** guarda libros en *Futuras lecturas* o crea tantas listas temáticas como quieras.
- **Compatibilidad con Mistbook:** desde **Ajustes** o desde tu biblioteca puedes **importar** tu historial, estanterías y valoraciones en formato **CSV** o **JSON** (compatible con **Mistbook**, **Goodreads** y **The StoryGraph**), así como **exportar** tu biblioteca de Hipatia en cualquiera de los dos formatos.
- **Perfil y logros:** personaliza tu avatar, biografía y escaparate de libros favoritos, y desbloquea hasta **18 logros** repartidos en 5 categorías (*Lectura*, *Crítica*, *Club*, *Listas* y *Constancia*).

### Lector integrado EPUB y PDF
- **Temas de papel:** elige entre **Automático**, **Día**, **Papiro**, **Noche** y **AMOLED**.
- **Tipografía y diseño (`Aa`):** ajusta tamaño de texto, interlineado, márgenes, alineación, modo scroll continuo y escoge entre fuentes optimizadas para lectura y accesibilidad: **Original**, **Literata**, **Lora**, **Crimson Pro**, **Atkinson Hyperlegible**, **OpenDyslexic** y **Sans Serif**.
- **Filtro de luz azul:** suaviza la pantalla para leer de noche con menos fatiga visual.
- **Herramientas de estudio:** subraya pasajes, guarda notas en tu cuaderno, añade marcadores y busca palabras dentro del libro.
- **Lectura en voz alta (TTS):** escucha tus libros con el reproductor de voz integrado.
- **Lector externo:** si lo prefieres, puedes abrir cualquier libro con otra aplicación de lectura instalada en tu dispositivo.

### Catálogo y ajustes de Z-Library
- En la pestaña **Biblioteca** puedes buscar libros en fuentes abiertas como **OpenLibrary**, **Internet Archive** y **Project Gutenberg**, además de catálogos adicionales.
- En **Ajustes** puedes:
  - **Vincular tu cuenta de Z-Library** (opcional): inicia sesión con tu cuenta o mediante el navegador integrado para descargar libros directamente. También puedes buscar en el catálogo sin necesidad de tener cuenta.
  - **Configurar las fuentes de búsqueda:** deja el modo automático activado o gestiona manualmente qué catálogos quieres utilizar.

---

## Permisos de la aplicación

Hipatia solicita únicamente los permisos imprescindibles para funcionar:

- **Internet y estado de red:** necesarios para sincronizar tus clubes, encuestas, calendario y biblioteca en la nube, así como para buscar y descargar libros.
- **Notificaciones *(opcional, Android 13 o superior)*:** solo se usan si activas los recordatorios locales de eventos del club o cierres de encuestas.
- **Acceso a archivos seleccionados:** la app no explora tu almacenamiento completo; únicamente accede a los archivos **EPUB**, **PDF**, imágenes o listas **CSV/JSON** que tú elijas manualmente al importar o cambiar tu avatar.

---

## Preguntas frecuentes (FAQ)

**¿Qué APK descargo si no sé cuál es la arquitectura de mi móvil?**  
Descarga el archivo **`universal`**. Funciona en todos los dispositivos compatibles. Si quieres un archivo más pequeño y tu móvil es de los últimos años, **`arm64-v8a`** suele ser el adecuado.

**¿Puedo usar Hipatia sin unirme a ningún club?**  
Sí. Al entrar puedes omitir la pantalla del club y usar la biblioteca personal, las listas y el lector EPUB/PDF sin pertenecer a ningún grupo.

**¿Es obligatorio vincular una cuenta de Z-Library?**  
No, es totalmente opcional. Puedes usar la app con tus propios archivos EPUB/PDF, buscar en fuentes abiertas o consultar el catálogo sin iniciar sesión en Z-Library.

**¿Por qué no puedo dar mis dos votos al libro que yo propuse?**  
Para que las votaciones del club sean equilibradas, cada miembro tiene **2 votos** por encuesta y solo puede destinar **1 voto como máximo** a una propuesta propia.

**¿Puedo traer mi historial desde Goodreads, The StoryGraph o Mistbook?**  
Sí. Ve a **Ajustes** y abre la opción de **Mistbook** para importar tu archivo CSV o JSON con tus libros, estanterías y valoraciones.

**¿Puedo estar en más de un club a la vez?**  
Sí. Desde el selector de club en la parte superior puedes unirte a otros clubes con su código de invitación o crear uno nuevo y alternar entre ellos cuando quieras.

---

## Créditos

Hipatia es posible gracias a proyectos de código abierto y plataformas culturales abiertas:

- **[OpenlibExtended](https://github.com/warreth/OpenlibExtended)** — Referencia para la búsqueda multi-fuente y normalización de catálogo.
- **[Readium Kotlin Toolkit](https://github.com/readium/kotlin-toolkit)** — Motor de lectura EPUB/PDF, navegación y síntesis de voz (TTS).
- **[Jetpack Compose](https://developer.android.com/compose) y Material 3** — Interfaz de usuario en Android.
- **[Firebase](https://firebase.google.com/)** — Autenticación y sincronización en tiempo real.
- **[OkHttp](https://square.github.io/okhttp/)**, **[Jsoup](https://jsoup.org/)**, **[Coil](https://coil-kt.github.io/coil/)** y **[Android Image Cropper](https://github.com/CanHub/Android-Image-Cropper)**.
- **Ecosistema abierto:** [OpenLibrary](https://openlibrary.org/), [Internet Archive](https://archive.org/), [Project Gutenberg / Gutendex](https://gutendex.com/) y compatibilidad con **Mistbook**.

---

## Licencia

Hipatia se distribuye bajo la licencia **GNU General Public License v3.0 (GPL-3.0)**. Puedes consultar el texto completo en el archivo [LICENSE](LICENSE).
