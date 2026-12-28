package org.webgpt.app

import android.util.Log
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import java.net.URLDecoder
import java.util.Locale

/**
 * File-name helpers shared by downloads and shared files.
 *
 * Every input here is site- or provider-supplied and its length is the
 * sender's choice, so each entry point bounds what it copies before it
 * copies it: a name, header or type far longer than any real one is
 * refused or cut down first, never trimmed, regex-scanned or decoded
 * whole. Reading the type off a data URL in particular must not copy
 * the payload just to look at its first few characters. The platform
 * guessers (URLUtil, MimeTypeMap) are guarded too: a throw from one
 * falls back to a plain name instead of failing the save.
 */
object FileNames {

    private const val TAG = SiteConfig.LOG_TAG
    /** Generic type used when nothing better is known. */
    const val DEFAULT_MIME = "application/octet-stream"

    private const val MAX_NAME_LENGTH = 200

    /** Longest name worth cleaning up; beyond this only its extension is kept. */
    private const val MAX_INPUT_NAME_CHARS = 4096

    /** Longest Content-Disposition header worth scanning for a name. */
    private const val MAX_DISPOSITION_CHARS = 8192

    /** Longest download address handed to the platform name guesser. */
    private const val MAX_URL_CHARS = 16384

    /** Longest MIME type token worth matching; real types are far shorter. */
    private const val MAX_MIME_CHARS = 128

    /**
     * The same cap in UTF-8 bytes: 200 CJK or emoji characters are far more
     * than a folder entry holds (255 bytes), and the save paths add a
     * clash number on top, so the byte length is capped too.
     */
    private const val MAX_NAME_BYTES = 200

    /** Longest suffix still treated as an extension worth keeping whole. */
    private const val MAX_EXTENSION_LENGTH = 16

    /**
     * Characters a phone folder cannot hold: path separators, the FAT set,
     * and control characters. A site or a sharing app can put any of them
     * in a name; left in, the save fails instead of landing cleaned up.
     * Invisible direction-changing and zero-width characters go too: a
     * right-to-left override can make an executable read as a document in
     * the downloads list, which is a lie about what was saved. The joiner
     * and non-joiner stay: real names in several scripts need them.
     */
    private val UNSAFE_NAME_CHARS = Regex("[\\u0000-\\u001F\\u007F\\u00AD\\u061C\\u180E\\u200B\\u200E\\u200F\\u202A-\\u202E\\u2060\\u2066-\\u2069\\uFEFF/:*?\"<>|\\\\]")

    /** RFC 5987 form: filename*=UTF-8''informe%202026.pdf (language tag allowed). */
    private val DISPOSITION_EXTENDED = Regex(
        "filename\\*=\\s*(?:[^';\\s]+)?'[^']*'([^;]+)",
        RegexOption.IGNORE_CASE,
    )

    /** Plain quoted form: filename="a;b.pdf" (a quoted semicolon is part of the name). */
    private val DISPOSITION_QUOTED = Regex(
        "filename=\\s*\"([^\"]+)\"",
        RegexOption.IGNORE_CASE,
    )

    /** Plain form: filename=x.pdf (trailing parameters allowed). */
    private val DISPOSITION_PLAIN = Regex(
        "filename=\\s*(?:UTF-8'')?([^\";]+)",
        RegexOption.IGNORE_CASE,
    )

    /** Extensions recognised when a name is nothing but ".ext". */
    private val KNOWN_EXTENSIONS = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "apk", "zip",
        "md", "txt", "html", "htm", "csv", "json", "png", "jpg", "jpeg",
        "webp", "gif", "svg", "avif", "bmp", "mp3", "ogg", "wav", "mp4",
        "webm", "mov", "epub", "ics", "vcf", "tar", "bz2", "xz", "zst",
        "mid", "avi", "flv", "woff", "woff2", "ttf", "otf", "ttc", "rtf", "ps",
        "sqlite3", "wasm", "cab", "rpm", "deb", "aiff", "amr", "awb",
        "aac", "exe", "dll", "elf", "dex", "chm", "msi", "parquet",
        "arrow", "avro", "h5", "hdf5", "npy", "gguf", "psd", "glb",
        "blend", "dwg", "dxf", "ply", "dae", "x3d", "gltf", "qcow2", "vhdx", "vmdk", "vdi", "e01",
        "simg", "squashfs", "cramfs", "mobi", "azw", "azw3",
        "djvu", "djv", "lit", "cbz", "cbr", "dcm", "fits", "fit",
        "fts", "nc", "pcap", "pcapng", "cap", "nii", "fbx",
        "usd", "usda", "usdc", "usdz", "wrl", "step", "3mf",
        "vtt", "ass", "ssa", "srt", "m3u", "m3u8", "xm", "it",
        "s3m", "mod", "nsf", "spc", "vgm", "vgz", "sid",
        "lz", "lzo", "bz3", "sz", "snappy", "arj", "ace",
        "lzh", "lha", "cpio", "z", "wv", "ape", "mpc",
        "tta", "shn", "dsf", "dff", "ra", "au", "snd",
        "voc", "ac3", "dts", "caf", "w64", "mka", "mkv",
        "m4a", "m4b", "m4v", "mpg", "mpeg", "vob", "ts",
        "m2ts", "mts", "rm", "rmvb", "ivf", "f4v", "f4a",
        "qoi", "exr", "dds", "ktx", "ktx2", "icns", "mng",
        "jng", "flif", "bpg", "jxr", "hdr", "xpm", "xcf",
        "dpx", "cin", "pcx", "sgi", "ras", "pbm", "pgm",
        "ppm", "pam", "cur", "jpx", "jpm", "whl", "xpi",
        "msix", "appx", "msixbundle", "appxbundle", "vsix",
        "nupkg", "ipa", "gem", "crate", "snap", "appimage",
        "crx", "xar", "pkg", "jar", "war", "ear", "kml", "kmz",
        "gpx", "geojson", "tcx", "osm", "torrent", "pem", "crt",
        "rss", "atom", "opml", "rdf", "mpd", "ttml", "smil", "smi",
        "musicxml", "mxl", "mml", "tei", "xbrl", "opf", "ncx", "fb2",
        "xsl", "xslt", "wsdl", "srx", "xrd", "xml",
        "ssml", "grxml", "pls", "vxml",
        "emotionml", "inkml", "emma", "ccxml", "meta4", "davmount",
        "mods", "mets", "mads", "sbml",
        "xspf", "premis", "owl", "xbel",
        "xliff", "xlf", "tmx", "ead", "mei",
        "sedml", "nexml", "phyloxml", "omdoc", "cpl",
        "soap", "rsd", "sld", "wml", "xul", "plist", "abw",
        "glade", "ui", "mm", "dia", "gml",
        "graphml", "cml", "xdp", "xfdf", "scxml", "xpl",
        "swidtag", "yin", "cellml", "metalink",
        "dist", "ismc", "dd", "xdm",
        "jnlp", "asx", "wax", "wvx", "wmx", "sla",
        "mscx", "xmi", "kdenlive",
        "mmp", "sif", "ofx",
        "xfdl", "landxml",
        "csl", "drawio", "dr",
        "cdxml", "wpl", "qfx", "qbo",
        "bmml", "gnucash",
        "lmx", "ddf",
        "dotx", "docm", "dotm",
        "xltx", "xlsm", "xltm", "xlsb", "potx", "ppsx", "pptm",
        "potm", "ppsm", "vsdx", "vstx", "vssx", "odg", "odf",
        "odc", "odb", "odi", "ott", "ots", "otp", "otg",
        "pcf", "bdf", "pfa", "pfb", "psf",
    )

    /** A MIME type shape worth handing to MediaStore or an intent. */
    private val MIME_SHAPE = Regex("[a-z0-9!#$&^_.+\\-]+/[a-z0-9!#$&^_.+\\-]+")

    /** MimeTypeMap misses some of these (docx, md) on a number of devices. */
    private val MIME_EXTENSIONS = mapOf(
        "application/pdf" to "pdf",
        "application/msword" to "doc",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
        "application/vnd.android.package-archive" to "apk",
        "application/zip" to "zip",
        "text/markdown" to "md",
        "text/x-markdown" to "md",
        "text/plain" to "txt",
        "text/html" to "html",
        "text/csv" to "csv",
        "application/json" to "json",
        "image/png" to "png",
        "image/jpeg" to "jpg",
        "image/webp" to "webp",
        "image/gif" to "gif",
        "image/svg+xml" to "svg",
        "image/avif" to "avif",
        "image/bmp" to "bmp",
        "image/heic" to "heic",
        "image/heif" to "heif",
        "image/jxl" to "jxl",
        "image/jp2" to "jp2",
        "image/tiff" to "tiff",
        "image/x-icon" to "ico",
        "audio/mpeg" to "mp3",
        "audio/ogg" to "ogg",
        "audio/wav" to "wav",
        "audio/x-wav" to "wav",
        "audio/flac" to "flac",
        "audio/mp4" to "m4a",
        "video/mp4" to "mp4",
        "video/quicktime" to "mov",
        "video/webm" to "webm",
        "application/gzip" to "gz",
        "application/x-7z-compressed" to "7z",
        "application/vnd.rar" to "rar",
        "application/epub+zip" to "epub",
        "application/vnd.oasis.opendocument.text" to "odt",
        "application/vnd.oasis.opendocument.spreadsheet" to "ods",
        "application/vnd.oasis.opendocument.presentation" to "odp",
        "application/x-tar" to "tar",
        "application/x-bzip2" to "bz2",
        "application/x-xz" to "xz",
        "application/zstd" to "zst",
        "application/x-lz4" to "lz4",
        "audio/midi" to "mid",
        "video/x-msvideo" to "avi",
        "video/x-ms-asf" to "asf",
        "video/x-ms-wmv" to "wmv",
        "audio/x-ms-wma" to "wma",
        "video/x-flv" to "flv",
        "video/3gpp" to "3gp",
        "video/3gpp2" to "3g2",
        "font/woff" to "woff",
        "font/woff2" to "woff2",
        "font/ttf" to "ttf",
        "font/otf" to "otf",
        "font/collection" to "ttc",
        "application/x-font-pcf" to "pcf",
        "application/font-pcf" to "pcf",
        "font/pcf" to "pcf",
        "application/x-font-bdf" to "bdf",
        "application/font-bdf" to "bdf",
        "font/bdf" to "bdf",
        "application/x-font-type1" to "pfa",
        "application/font-type1" to "pfa",
        "font/type1" to "pfa",
        "application/x-font-linux-psf" to "psf",
        "application/font-linux-psf" to "psf",
        "font/psf" to "psf",
        "application/rtf" to "rtf",
        "text/rtf" to "rtf",
        "application/postscript" to "ps",
        "application/eps" to "eps",
        "application/vnd.sqlite3" to "sqlite3",
        "application/wasm" to "wasm",
        "application/vnd.ms-cab-compressed" to "cab",
        "application/x-rpm" to "rpm",
        "application/x-archive" to "a",
        "application/vnd.debian.binary-package" to "deb",
        "audio/x-aiff" to "aiff",
        "audio/aiff" to "aiff",
        "audio/amr" to "amr",
        "audio/amr-wb" to "awb",
        "audio/aac" to "aac",
        "application/x-elf" to "elf",
        "application/vnd.microsoft.portable-executable" to "exe",
        "application/x-mach-binary" to "bin",
        "application/vnd.android.dex" to "dex",
        "application/vnd.ms-htmlhelp" to "chm",
        "application/x-msi" to "msi",
        "application/vnd.ms-outlook" to "msg",
        "application/vnd.apache.parquet" to "parquet",
        "application/vnd.apache.arrow.file" to "arrow",
        "application/vnd.apache.avro" to "avro",
        "application/x-hdf5" to "h5",
        "application/x-npy" to "npy",
        "application/x-gguf" to "gguf",
        "image/vnd.adobe.photoshop" to "psd",
        "application/x-photoshop" to "psd",
        "model/gltf-binary" to "glb",
        "model/gltf+json" to "gltf",
        "application/gltf+json" to "gltf",
        "application/x-blender" to "blend",
        "image/vnd.dwg" to "dwg",
        "application/acad" to "dwg",
        "image/vnd.dxf" to "dxf",
        "image/x-dxf" to "dxf",
        "application/dxf" to "dxf",
        "application/x-dxf" to "dxf",
        "model/ply" to "ply",
        "model/x-ply" to "ply",
        "application/x-ply" to "ply",
        "model/vnd.collada+xml" to "dae",
        "model/collada+xml" to "dae",
        "application/vnd.collada+xml" to "dae",
        "model/x3d+xml" to "x3d",
        "application/x3d+xml" to "x3d",
        "model/x3d" to "x3d",
        "application/x-qemu-disk" to "qcow2",
        "application/x-vhdx" to "vhdx",
        "application/x-vmdk" to "vmdk",
        "application/x-virtualbox-vdi" to "vdi",
        "application/x-ewf" to "e01",
        "application/vnd.android.sparse-image" to "simg",
        "application/vnd.squashfs" to "squashfs",
        "application/x-cramfs" to "cramfs",
        "application/x-mobipocket-ebook" to "mobi",
        "application/vnd.amazon.ebook" to "azw",
        "application/vnd.amazon.mobi8-ebook" to "azw3",
        "image/vnd.djvu" to "djvu",
        "application/x-djvu" to "djvu",
        "application/x-ms-reader" to "lit",
        "application/vnd.comicbook+zip" to "cbz",
        "application/vnd.comicbook-rar" to "cbr",
        "application/dicom" to "dcm",
        "application/fits" to "fits",
        "image/fits" to "fits",
        "application/x-netcdf" to "nc",
        "application/netcdf" to "nc",
        "application/vnd.tcpdump.pcap" to "pcap",
        "application/x-pcap" to "pcap",
        "application/x-pcapng" to "pcapng",
        "application/x-nifti" to "nii",
        "application/vnd.autodesk.fbx" to "fbx",
        "model/x-fbx" to "fbx",
        "model/vnd.usd" to "usd",
        "model/vnd.usda" to "usda",
        "model/vnd.usdc" to "usdc",
        "model/vnd.usdz+zip" to "usdz",
        "model/vrml" to "wrl",
        "x-world/x-vrml" to "wrl",
        "application/step" to "step",
        "model/step" to "step",
        "model/3mf" to "3mf",
        "text/calendar" to "ics",
        "text/x-vcalendar" to "ics",
        "application/ics" to "ics",
        "text/vcard" to "vcf",
        "text/x-vcard" to "vcf",
        "text/directory" to "vcf",
        "text/vtt" to "vtt",
        "text/x-ssa" to "ass",
        "text/x-ass" to "ass",
        "application/x-ass" to "ass",
        "audio/x-mpegurl" to "m3u",
        "audio/mpegurl" to "m3u",
        "application/x-mpegurl" to "m3u",
        "application/vnd.apple.mpegurl" to "m3u8",
        "audio/x-xm" to "xm",
        "audio/x-it" to "it",
        "audio/x-s3m" to "s3m",
        "audio/x-mod" to "mod",
        "audio/x-nsf" to "nsf",
        "audio/x-spc" to "spc",
        "audio/x-vgm" to "vgm",
        "audio/x-vgz" to "vgz",
        "audio/prs.sid" to "sid",
        "audio/x-sid" to "sid",
        "application/x-lzip" to "lz",
        "application/lzip" to "lz",
        "application/x-lzop" to "lzo",
        "application/x-bzip3" to "bz3",
        "application/x-snappy-framed" to "sz",
        "application/snappy-framed" to "sz",
        "application/x-arj" to "arj",
        "application/arj" to "arj",
        "application/x-ace-compressed" to "ace",
        "application/x-ace" to "ace",
        "application/x-lzh-compressed" to "lzh",
        "application/x-lha" to "lha",
        "application/x-lzh" to "lzh",
        "application/x-compress" to "Z",
        "application/x-cpio" to "cpio",
        "application/cpio" to "cpio",
        "audio/x-wavpack" to "wv",
        "audio/x-ape" to "ape",
        "audio/x-musepack" to "mpc",
        "audio/x-tta" to "tta",
        "audio/x-shorten" to "shn",
        "audio/x-dsf" to "dsf",
        "audio/x-dff" to "dff",
        "audio/vnd.rn-realaudio" to "ra",
        "audio/x-pn-realaudio" to "ra",
        "audio/basic" to "au",
        "audio/x-au" to "au",
        "audio/x-voc" to "voc",
        "audio/ac3" to "ac3",
        "audio/vnd.dts" to "dts",
        "audio/x-dts" to "dts",
        "audio/x-caf" to "caf",
        "audio/x-w64" to "w64",
        "audio/x-matroska" to "mka",
        "video/x-matroska" to "mkv",
        "audio/x-m4b" to "m4b",
        "audio/m4a" to "m4a",
        "video/x-m4v" to "m4v",
        "video/mpeg" to "mpg",
        "video/x-mpeg" to "mpg",
        "video/x-vob" to "vob",
        "video/dvd" to "vob",
        "video/mp2t" to "ts",
        "video/x-mpegts" to "ts",
        "video/x-m2ts" to "m2ts",
        "application/vnd.rn-realmedia" to "rm",
        "video/vnd.rn-realvideo" to "rm",
        "video/x-ivf" to "ivf",
        "video/x-f4v" to "f4v",
        "audio/x-f4a" to "f4a",
        "image/qoi" to "qoi",
        "image/x-exr" to "exr",
        "image/exr" to "exr",
        "image/vnd.ms-dds" to "dds",
        "image/x-dds" to "dds",
        "image/ktx" to "ktx",
        "image/ktx2" to "ktx2",
        "image/x-icns" to "icns",
        "image/icns" to "icns",
        "image/x-mng" to "mng",
        "image/x-jng" to "jng",
        "image/flif" to "flif",
        "image/bpg" to "bpg",
        "image/vnd.ms-photo" to "jxr",
        "image/jxr" to "jxr",
        "image/vnd.radiance" to "hdr",
        "image/x-hdr" to "hdr",
        "image/x-xpixmap" to "xpm",
        "image/x-xcf" to "xcf",
        "image/x-dpx" to "dpx",
        "image/dpx" to "dpx",
        "image/x-cineon" to "cin",
        "image/vnd.zbrush.pcx" to "pcx",
        "image/x-pcx" to "pcx",
        "image/x-sgi" to "sgi",
        "image/sgi" to "sgi",
        "image/x-sun-raster" to "ras",
        "image/x-portable-bitmap" to "pbm",
        "image/x-portable-graymap" to "pgm",
        "image/x-portable-pixmap" to "ppm",
        "image/x-portable-anymap" to "pam",
        "image/x-pbm" to "pbm",
        "image/x-pgm" to "pgm",
        "image/x-ppm" to "ppm",
        "image/x-pam" to "pam",
        "image/jpx" to "jpx",
        "image/jpm" to "jpm",
        "application/x-wheel+zip" to "whl",
        "application/x-xpinstall" to "xpi",
        "application/msix" to "msix",
        "application/appx" to "appx",
        "application/msixbundle" to "msixbundle",
        "application/appxbundle" to "appxbundle",
        "application/x-vsix" to "vsix",
        "application/x-nupkg" to "nupkg",
        "application/x-java-archive" to "jar",
        "application/vnd.snap" to "snap",
        "application/x-snap" to "snap",
        "application/x-xar" to "xar",
        "application/x-chrome-extension" to "crx",
        "application/vnd.appimage" to "AppImage",
        "application/x-appimage" to "AppImage",
        "application/vnd.google-earth.kml+xml" to "kml",
        "application/vnd.google-earth.kml" to "kml",
        "application/x-kml" to "kml",
        "application/vnd.google-earth.kmz" to "kmz",
        "application/vnd.google-earth.kmz+xml" to "kmz",
        "application/x-kmz" to "kmz",
        "application/gpx+xml" to "gpx",
        "application/gpx" to "gpx",
        "application/x-gpx+xml" to "gpx",
        "application/vnd.garmin.tcx+xml" to "tcx",
        "application/x-osm+xml" to "osm",
        "application/geo+json" to "geojson",
        "application/vnd.geo+json" to "geojson",
        "text/geo+json" to "geojson",
        "application/x-bittorrent" to "torrent",
        "application/x-torrent" to "torrent",
        "application/torrent" to "torrent",
        "application/x-pem-file" to "pem",
        "application/pem-certificate-chain" to "pem",
        "application/x-pem-certificate" to "pem",
        "application/rss+xml" to "rss",
        "application/x-rss+xml" to "rss",
        "text/rss+xml" to "rss",
        "application/rdf+xml" to "rdf",
        "application/atom+xml" to "atom",
        "application/x-atom+xml" to "atom",
        "application/x-opml+xml" to "opml",
        "application/x-opml" to "opml",
        "text/x-opml" to "opml",
        "application/dash+xml" to "mpd",
        "video/vnd.mpeg.dash.mpd" to "mpd",
        "application/ttml+xml" to "ttml",
        "application/x-ttml+xml" to "ttml",
        "application/smil+xml" to "smil",
        "application/smil" to "smil",
        "application/vnd.recordare.musicxml+xml" to "musicxml",
        "application/musicxml+xml" to "musicxml",
        "application/x-musicxml+xml" to "musicxml",
        "application/vnd.recordare.musicxml" to "mxl",
        "application/mathml+xml" to "mml",
        "application/mathml-content+xml" to "mml",
        "application/mathml-presentation+xml" to "mml",
        "application/tei+xml" to "tei",
        "application/x-tei+xml" to "tei",
        "application/xbrl+xml" to "xbrl",
        "application/x-xbrl+xml" to "xbrl",
        "application/oebps-package+xml" to "opf",
        "application/opf+xml" to "opf",
        "application/x-dtbncx+xml" to "ncx",
        "application/x-fictionbook+xml" to "fb2",
        "application/fictionbook+xml" to "fb2",
        "application/xslt+xml" to "xslt",
        "application/x-xslt+xml" to "xslt",
        "text/xsl" to "xsl",
        "application/wsdl+xml" to "wsdl",
        "application/x-wsdl+xml" to "wsdl",
        "application/sparql-results+xml" to "srx",
        "application/x-sparql-results+xml" to "srx",
        "application/xrd+xml" to "xrd",
        "application/x-xrd+xml" to "xrd",
        "application/samlmetadata+xml" to "xml",
        "application/x-samlmetadata+xml" to "xml",
        "application/pidf+xml" to "xml",
        "application/x-pidf+xml" to "xml",
        "application/resource-lists+xml" to "xml",
        "application/x-resource-lists+xml" to "xml",
        "application/rls-services+xml" to "xml",
        "application/x-rls-services+xml" to "xml",
        "application/watcherinfo+xml" to "xml",
        "application/x-watcherinfo+xml" to "xml",
        "application/conference-info+xml" to "xml",
        "application/x-conference-info+xml" to "xml",
        "application/dialog-info+xml" to "xml",
        "application/x-dialog-info+xml" to "xml",
        "application/reginfo+xml" to "xml",
        "application/x-reginfo+xml" to "xml",
        "application/xcap-diff+xml" to "xml",
        "application/x-xcap-diff+xml" to "xml",
        "application/ssml+xml" to "ssml",
        "application/x-ssml+xml" to "ssml",
        "application/srgs+xml" to "grxml",
        "application/x-srgs+xml" to "grxml",
        "application/pls+xml" to "pls",
        "application/x-pls+xml" to "pls",
        "application/voicexml+xml" to "vxml",
        "application/x-voicexml+xml" to "vxml",
        "application/emotionml+xml" to "emotionml",
        "application/x-emotionml+xml" to "emotionml",
        "application/inkml+xml" to "inkml",
        "application/x-inkml+xml" to "inkml",
        "application/emma+xml" to "emma",
        "application/x-emma+xml" to "emma",
        "application/ccxml+xml" to "ccxml",
        "application/x-ccxml+xml" to "ccxml",
        "application/vcard+xml" to "xml",
        "application/x-vcard+xml" to "xml",
        "application/calendar+xml" to "xml",
        "application/x-calendar+xml" to "xml",
        "application/metalink4+xml" to "meta4",
        "application/x-metalink4+xml" to "meta4",
        "application/davmount+xml" to "davmount",
        "application/x-davmount+xml" to "davmount",
        "application/mods+xml" to "mods",
        "application/x-mods+xml" to "mods",
        "application/mets+xml" to "mets",
        "application/x-mets+xml" to "mets",
        "application/mads+xml" to "mads",
        "application/x-mads+xml" to "mads",
        "application/sbml+xml" to "sbml",
        "application/x-sbml+xml" to "sbml",
        "application/xspf+xml" to "xspf",
        "application/x-xspf+xml" to "xspf",
        "application/premis+xml" to "premis",
        "application/x-premis+xml" to "premis",
        "application/owl+xml" to "owl",
        "application/x-owl+xml" to "owl",
        "application/xbel+xml" to "xbel",
        "application/x-xbel+xml" to "xbel",
        "application/xliff+xml" to "xliff",
        "application/x-xliff+xml" to "xliff",
        "application/tmx+xml" to "tmx",
        "application/x-tmx+xml" to "tmx",
        "application/ead+xml" to "ead",
        "application/x-ead+xml" to "ead",
        "application/mei+xml" to "mei",
        "application/x-mei+xml" to "mei",
        "application/sedml+xml" to "sedml",
        "application/x-sedml+xml" to "sedml",
        "application/nexml+xml" to "nexml",
        "application/x-nexml+xml" to "nexml",
        "application/phyloxml+xml" to "phyloxml",
        "application/x-phyloxml+xml" to "phyloxml",
        "application/omdoc+xml" to "omdoc",
        "application/x-omdoc+xml" to "omdoc",
        "application/sru+xml" to "xml",
        "application/x-sru+xml" to "xml",
        "application/xcap-caps+xml" to "xml",
        "application/x-xcap-caps+xml" to "xml",
        "application/pidf-diff+xml" to "xml",
        "application/x-pidf-diff+xml" to "xml",
        "application/cpl+xml" to "cpl",
        "application/x-cpl+xml" to "cpl",
        "application/soap+xml" to "soap",
        "application/x-soap+xml" to "soap",
        "application/rsd+xml" to "rsd",
        "application/x-rsd+xml" to "rsd",
        "application/rfc+xml" to "xml",
        "application/x-rfc+xml" to "xml",
        "application/epp+xml" to "xml",
        "application/x-epp+xml" to "xml",
        "application/xenc+xml" to "xml",
        "application/x-xenc+xml" to "xml",
        "application/vnd.etsi.tsl+xml" to "xml",
        "application/tsl+xml" to "xml",
        "application/vnd.ogc.sld+xml" to "sld",
        "application/sld+xml" to "sld",
        "application/vnd.syncml+xml" to "xml",
        "application/syncml+xml" to "xml",
        "application/vnd.iptc.g2.newsitem+xml" to "xml",
        "application/newsitem+xml" to "xml",
        "application/vnd.iptc.g2.conceptitem+xml" to "xml",
        "application/conceptitem+xml" to "xml",
        "application/vnd.iptc.g2.packageitem+xml" to "xml",
        "application/packageitem+xml" to "xml",
        "application/vnd.iptc.g2.planningitem+xml" to "xml",
        "application/planningitem+xml" to "xml",
        "application/atomcat+xml" to "atomcat",
        "application/x-atomcat+xml" to "atomcat",
        "application/atomsvc+xml" to "atomsvc",
        "application/x-atomsvc+xml" to "atomsvc",
        "application/vnd.iptc.g2.knowledgeitem+xml" to "xml",
        "application/knowledgeitem+xml" to "xml",
        "application/vnd.ogc.wms_xml" to "xml",
        "application/wms+xml" to "xml",
        "text/vnd.wap.wml" to "wml",
        "application/vnd.wap.wml+xml" to "wml",
        "application/vnd.mozilla.xul+xml" to "xul",
        "application/x-xul+xml" to "xul",
        "application/x-plist" to "plist",
        "application/plist" to "plist",
        "application/x-abiword" to "abw",
        "application/abiword" to "abw",
        "application/x-glade" to "glade",
        "application/x-glade+xml" to "glade",
        "application/x-designer" to "ui",
        "application/x-qt-designer" to "ui",
        "application/x-freemind" to "mm",
        "application/freemind" to "mm",
        "application/x-dia-diagram" to "dia",
        "application/x-dia" to "dia",
        "application/vnd.ogc.gml+xml" to "gml",
        "application/gml+xml" to "gml",
        "application/vnd.ogc.wfs_xml" to "xml",
        "application/wfs+xml" to "xml",
        "application/vnd.ogc.wcs_xml" to "xml",
        "application/wcs+xml" to "xml",
        "application/vnd.ogc.se_xml" to "xml",
        "application/ogc-se+xml" to "xml",
        "application/graphml+xml" to "graphml",
        "application/x-graphml+xml" to "graphml",
        "chemical/x-cml" to "cml",
        "application/cml+xml" to "cml",
        "application/x-dtbook+xml" to "xml",
        "application/dtbook+xml" to "xml",
        "application/vnd.adobe.xdp+xml" to "xdp",
        "application/xdp+xml" to "xdp",
        "application/vnd.adobe.xfdf" to "xfdf",
        "application/xfdf+xml" to "xfdf",
        "application/scxml+xml" to "scxml",
        "application/x-scxml+xml" to "scxml",
        "application/xproc+xml" to "xpl",
        "application/x-xproc+xml" to "xpl",
        "application/swid+xml" to "swidtag",
        "application/x-swid+xml" to "swidtag",
        "application/oai-pmh+xml" to "xml",
        "application/x-oai-pmh+xml" to "xml",
        "application/vnd.ogc.csw_xml" to "xml",
        "application/csw+xml" to "xml",
        "application/xacml+xml" to "xml",
        "application/x-xacml+xml" to "xml",
        "application/vnd.ogc.ows_xml" to "xml",
        "application/ows+xml" to "xml",
        "application/vnd.iptc.g2.catalogitem+xml" to "xml",
        "application/catalogitem+xml" to "xml",
        "application/newsml+xml" to "xml",
        "application/x-newsml+xml" to "xml",
        "application/vnd.ogc.filter+xml" to "xml",
        "application/filter+xml" to "xml",
        "application/lost+xml" to "xml",
        "application/x-lost+xml" to "xml",
        "application/pskc+xml" to "pskcxml",
        "application/x-pskc+xml" to "pskcxml",
        "application/problem+xml" to "xml",
        "application/x-problem+xml" to "xml",
        "application/samlassertion+xml" to "xml",
        "application/x-samlassertion+xml" to "xml",
        "application/load-control+xml" to "xml",
        "application/x-load-control+xml" to "xml",
        "application/senml+xml" to "xml",
        "application/x-senml+xml" to "xml",
        "application/yin+xml" to "yin",
        "application/x-yin+xml" to "yin",
        "application/held+xml" to "xml",
        "application/x-held+xml" to "xml",
        "application/xcap-error+xml" to "xml",
        "application/x-xcap-error+xml" to "xml",
        "application/xrds+xml" to "xml",
        "application/x-xrds+xml" to "xml",
        "application/dsig+xml" to "xml",
        "application/x-dsig+xml" to "xml",
        "application/urc-uisocketdesc+xml" to "xml",
        "application/x-urc-uisocketdesc+xml" to "xml",
        "application/urc-targetdesc+xml" to "xml",
        "application/x-urc-targetdesc+xml" to "xml",
        "application/cellml+xml" to "cellml",
        "application/x-cellml+xml" to "cellml",
        "application/marcxml+xml" to "xml",
        "application/x-marcxml+xml" to "xml",
        "application/rlmi+xml" to "xml",
        "application/x-rlmi+xml" to "xml",
        "application/xop+xml" to "xml",
        "application/x-xop+xml" to "xml",
        "application/metalink+xml" to "metalink",
        "application/x-metalink+xml" to "metalink",
        "application/patch-ops-error+xml" to "xml",
        "application/x-patch-ops-error+xml" to "xml",
        "application/resource-lists-diff+xml" to "xml",
        "application/x-resource-lists-diff+xml" to "xml",
        "application/yang-patch+xml" to "xml",
        "application/x-yang-patch+xml" to "xml",
        "application/vnd.apple.installer+xml" to "dist",
        "application/installer+xml" to "dist",
        "application/vnd.ms-sstr+xml" to "ismc",
        "application/sstr+xml" to "ismc",
        "application/vnd.oma.dd+xml" to "dd",
        "application/dd+xml" to "dd",
        "application/vnd.syncml.dm+xml" to "xdm",
        "application/dm+xml" to "xdm",
        "application/x-java-jnlp-file" to "jnlp",
        "application/x-java-jnlp" to "jnlp",
        "video/x-ms-asx" to "asx",
        "audio/x-ms-wax" to "wax",
        "video/x-ms-wvx" to "wvx",
        "video/x-ms-wmx" to "wmx",
        "application/vnd.scribus" to "sla",
        "application/x-scribus" to "sla",
        "application/vnd.ms-playready.initiator+xml" to "xml",
        "application/ms-playready.initiator+xml" to "xml",
        "application/x-musescore+xml" to "mscx",
        "application/musescore+xml" to "mscx",
        "application/vnd.xmi+xml" to "xmi",
        "application/xmi+xml" to "xmi",
        "text/x-xmi" to "xmi",
        "application/x-kdenlive" to "kdenlive",
        "application/vnd.kde.kdenlive" to "kdenlive",
        "application/vnd.ogc.citygml+xml" to "gml",
        "application/citygml+xml" to "gml",
        "application/x-lmms-project" to "mmp",
        "application/x-lmms" to "mmp",
        "application/x-eagle" to "xml",
        "application/eagle+xml" to "xml",
        "application/x-synfig" to "sif",
        "application/x-sif" to "sif",
        "application/x-ofx" to "ofx",
        "application/ofx" to "ofx",
        "application/vnd.xfdl" to "xfdl",
        "application/x-xfdl" to "xfdl",
        "application/vnd.iptc.g2.newsmessage+xml" to "xml",
        "application/newsmessage+xml" to "xml",
        "application/vnd.fdsn.stationxml+xml" to "xml",
        "application/stationxml+xml" to "xml",
        "application/x-landxml" to "landxml",
        "application/vnd.landxml+xml" to "landxml",
        "application/vnd.citationstyles.style+xml" to "csl",
        "application/citationstyles.style+xml" to "csl",
        "application/vnd.jgraph.mxfile" to "drawio",
        "application/x-drawio" to "drawio",
        "application/dash-patch+xml" to "xml",
        "application/x-dash-patch+xml" to "xml",
        "application/vnd.oma.drm.rights+xml" to "dr",
        "application/oma.drm.rights+xml" to "dr",
        "application/vnd.chemdraw+xml" to "cdxml",
        "chemical/x-cdxml" to "cdxml",
        "application/etsi.tsl+xml" to "xml",
        "application/vnd.ms-wpl" to "wpl",
        "application/vnd.intu.qfx" to "qfx",
        "application/vnd.intu.qbo" to "qbo",
        "application/vnd.cyclonedx+xml" to "xml",
        "application/cyclonedx+xml" to "xml",
        "application/vnd.balsamiq.bmml+xml" to "bmml",
        "application/bmml+xml" to "bmml",
        "application/x-gnucash" to "gnucash",
        "application/gnucash" to "gnucash",
        "application/vnd.ms-printing.printticket+xml" to "xml",
        "application/printticket+xml" to "xml",
        "application/vnd.nokia.landmarkcollection+xml" to "lmx",
        "application/landmarkcollection+xml" to "lmx",
        "application/vnd.syncml.dmddf+xml" to "ddf",
        "application/syncml.dmddf+xml" to "ddf",
        "application/vnd.wv.csp+xml" to "xml",
        "application/vnd.wv.csp.xml" to "xml",
        "application/vnd.wv.ssp+xml" to "xml",
        "application/vnd.wv.ssp.xml" to "xml",
        "application/im-iscomposing+xml" to "xml",
        "application/iscomposing+xml" to "xml",
        "application/kpml-request+xml" to "xml",
        "application/x-kpml-request+xml" to "xml",
        "application/kpml-response+xml" to "xml",
        "application/x-kpml-response+xml" to "xml",
        "application/poc-settings+xml" to "xml",
        "application/x-poc-settings+xml" to "xml",
        "application/3gpp-ims+xml" to "xml",
        "application/x-3gpp-ims+xml" to "xml",
        "application/vnd.etsi.simservs+xml" to "xml",
        "application/simservs+xml" to "xml",
        "application/vnd.3gpp.ussd+xml" to "xml",
        "application/3gpp.ussd+xml" to "xml",
        "application/vnd.3gpp.mid-call+xml" to "xml",
        "application/3gpp.mid-call+xml" to "xml",
        "application/vnd.3gpp.mcptt-info+xml" to "xml",
        "application/3gpp.mcptt-info+xml" to "xml",
        "application/vnd.3gpp.mcdata-info+xml" to "xml",
        "application/3gpp.mcdata-info+xml" to "xml",
        "application/vnd.3gpp.mcvideo-info+xml" to "xml",
        "application/3gpp.mcvideo-info+xml" to "xml",
        "application/vnd.3gpp.mcptt-location-info+xml" to "xml",
        "application/3gpp.mcptt-location-info+xml" to "xml",
        "application/vnd.3gpp.mcdata-location-info+xml" to "xml",
        "application/3gpp.mcdata-location-info+xml" to "xml",
        "application/vnd.3gpp.mcvideo-location-info+xml" to "xml",
        "application/3gpp.mcvideo-location-info+xml" to "xml",
        "application/vnd.3gpp.mcptt-mbms-usage-info+xml" to "xml",
        "application/3gpp.mcptt-mbms-usage-info+xml" to "xml",
        "application/vnd.3gpp.mcdata-mbms-usage-info+xml" to "xml",
        "application/3gpp.mcdata-mbms-usage-info+xml" to "xml",
        "application/vnd.3gpp.mcvideo-mbms-usage-info+xml" to "xml",
        "application/3gpp.mcvideo-mbms-usage-info+xml" to "xml",
        "application/vnd.3gpp.mcptt-mbs-usage-info+xml" to "xml",
        "application/3gpp.mcptt-mbs-usage-info+xml" to "xml",
        "application/vnd.3gpp.mcvideo-mbs-usage-info+xml" to "xml",
        "application/3gpp.mcvideo-mbs-usage-info+xml" to "xml",
        "application/vnd.3gpp.seal-info+xml" to "xml",
        "application/3gpp.seal-info+xml" to "xml",
        "application/vnd.3gpp.seal-unicast-info+xml" to "xml",
        "application/3gpp.seal-unicast-info+xml" to "xml",
        "application/vnd.3gpp.seal-mbms-usage-info+xml" to "xml",
        "application/3gpp.seal-mbms-usage-info+xml" to "xml",
        "application/vnd.3gpp.seal-mbs-usage-info+xml" to "xml",
        "application/3gpp.seal-mbs-usage-info+xml" to "xml",
        "application/vnd.3gpp.seal-network-qos-management-info+xml" to "xml",
        "application/3gpp.seal-network-qos-management-info+xml" to "xml",
        "application/vnd.3gpp.seal-app-comm-requirements-info+xml" to "xml",
        "application/3gpp.seal-app-comm-requirements-info+xml" to "xml",
        "application/vnd.3gpp.seal-location-info+xml" to "xml",
        "application/3gpp.seal-location-info+xml" to "xml",
        "text/vnd.wap.si" to "xml",
        "text/wap.si" to "xml",
        "text/vnd.wap.sl" to "xml",
        "text/wap.sl" to "xml",
        "text/vnd.wap.co" to "xml",
        "text/wap.co" to "xml",
        "text/vnd.wap.connectivity-xml" to "xml",
        "text/wap.connectivity-xml" to "xml",
        "text/vnd.wap.emn+xml" to "xml",
        "application/vnd.wap.emn+xml" to "xml",
        "text/wap.emn+xml" to "xml",
        "application/vnd.omads-email+xml" to "xml",
        "application/omads-email+xml" to "xml",
        "application/dicom+xml" to "xml",
        "application/cda+xml" to "xml",
        "application/xml+cda" to "cda",
        "application/auth-policy+xml" to "xml",
        "application/x-auth-policy+xml" to "xml",
        "application/common-policy+xml" to "xml",
        "application/opensearchdescription+xml" to "xml",
        "application/x-opensearchdescription+xml" to "xml",
        "application/vnd.oma.xcap-directory+xml" to "xml",
        "application/oma.xcap-directory+xml" to "xml",
        "application/directory+xml" to "xml",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.template" to "dotx",
        "application/vnd.ms-word.document.macroenabled.12" to "docm",
        "application/vnd.ms-word.template.macroenabled.12" to "dotm",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.template" to "xltx",
        "application/vnd.ms-excel.sheet.macroenabled.12" to "xlsm",
        "application/vnd.ms-excel.template.macroenabled.12" to "xltm",
        "application/vnd.ms-excel.sheet.binary.macroenabled.12" to "xlsb",
        "application/vnd.openxmlformats-officedocument.presentationml.template" to "potx",
        "application/vnd.openxmlformats-officedocument.presentationml.slideshow" to "ppsx",
        "application/vnd.ms-powerpoint.presentation.macroenabled.12" to "pptm",
        "application/vnd.ms-powerpoint.template.macroenabled.12" to "potm",
        "application/vnd.ms-powerpoint.slideshow.macroenabled.12" to "ppsm",
        "application/vnd.ms-visio.drawing" to "vsdx",
        "application/vnd.ms-visio.template" to "vstx",
        "application/vnd.ms-visio.stencil" to "vssx",
        "application/vnd.oasis.opendocument.graphics" to "odg",
        "application/vnd.oasis.opendocument.formula" to "odf",
        "application/vnd.oasis.opendocument.chart" to "odc",
        "application/vnd.oasis.opendocument.database" to "odb",
        "application/vnd.oasis.opendocument.image" to "odi",
        "application/vnd.oasis.opendocument.text-template" to "ott",
        "application/vnd.oasis.opendocument.spreadsheet-template" to "ots",
        "application/vnd.oasis.opendocument.presentation-template" to "otp",
        "application/vnd.oasis.opendocument.graphics-template" to "otg",
    )

    /**
     * Makes a site- or provider-supplied name safe to save under: unsafe
     * characters become underscores, a leading dot (a hidden file, or a
     * bare "." / "..") and trailing dots and spaces go, and the length is
     * capped in characters and UTF-8 bytes, keeping a plausible extension
     * whole. An over-long suffix after the last dot is not an extension:
     * keeping it whole used to ask for a negative-length stem and crash
     * the save outright.
     */
    fun sanitize(name: String): String {
        var n = dropUnpairedSurrogates(boundedName(name).replace(UNSAFE_NAME_CHARS, "_"))
            .trim()
            .trimEnd('.', ' ')
        if (n.isEmpty()) return "download"
        // A bare known extension (".pdf") keeps its type under a plain
        // stem; any other leading dot is a hidden-file marker and goes.
        if (n.startsWith(".") && n.substring(1).lowercase(Locale.ROOT) in KNOWN_EXTENSIONS) {
            return "download$n"
        }
        n = n.trimStart('.').trim().trimEnd('.', ' ')
        if (n.isEmpty()) return "download"

        val dot = n.lastIndexOf('.')
        val extension = if (dot > 0 && isExtension(n.substring(dot + 1))) {
            n.substring(dot)
        } else {
            ""
        }
        var stem = if (extension.isEmpty()) n else n.substring(0, dot)
        stem = stem.trimEnd('.', ' ')
        if (stem.isEmpty()) stem = "download"

        val stemCharLimit = MAX_NAME_LENGTH - extension.length
        if (stem.length > stemCharLimit) stem = stem.substring(0, stemCharLimit)
        stem = dropDanglingHighSurrogate(stem).trimEnd('.', ' ')
        val stemByteLimit = MAX_NAME_BYTES - extension.toByteArray(Charsets.UTF_8).size
        while (stem.isNotEmpty() && stem.toByteArray(Charsets.UTF_8).size > stemByteLimit) {
            stem = dropLastCodePoint(stem)
        }
        stem = stem.trimEnd('.', ' ')
        if (stem.isEmpty()) stem = "download"
        return stem + extension
    }

    /** Sanitizes a provider-supplied display name for use inside the cache directory. */
    fun sanitizeShared(name: String): String {
        // Emptiness without trimming a copy of a sender-sized string:
        // nothing but whitespace and dots means no name was supplied.
        // Past the input cap the scan itself would walk the whole
        // sender-sized string, so those go straight to sanitize, which
        // bounds them first and answers a plain name either way.
        if (name.length <= MAX_INPUT_NAME_CHARS &&
            name.all { it.isWhitespace() || it == '.' }
        ) return "shared_file"
        return sanitize(name)
    }

    /**
     * A name short enough to clean up. An over-long name keeps only a
     * plausible extension from its tail under a plain stem: copying and
     * regex-cleaning the whole thing to save at most [MAX_NAME_LENGTH]
     * characters of it would let the sender choose the memory spent.
     */
    private fun boundedName(name: String): String {
        if (name.length <= MAX_INPUT_NAME_CHARS) return name
        // Only a dot near the tail can start a plausible extension, so
        // only the tail is searched: scanning back through the whole
        // sender-sized name for a dot that cannot count would let the
        // sender choose the work spent on a name about to be dropped.
        val tailStart = maxOf(0, name.length - (MAX_EXTENSION_LENGTH + 2))
        val dotInTail = name.substring(tailStart).lastIndexOf('.')
        val dot = if (dotInTail < 0) -1 else tailStart + dotInTail
        val extension = if (dot >= 0 && name.length - dot - 1 in 1..MAX_EXTENSION_LENGTH &&
            isExtension(name.substring(dot + 1))
        ) {
            name.substring(dot)
        } else {
            ""
        }
        return "download$extension"
    }

    private fun isExtension(suffix: String): Boolean =
        suffix.length in 1..MAX_EXTENSION_LENGTH && suffix.all { it.isLetterOrDigit() }

    /** A provider name can carry half an emoji; a lone half cannot be saved. */
    private fun dropUnpairedSurrogates(text: String): String {
        if (text.none { it.isSurrogate() }) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> {
                    out.append(c).append(text[i + 1])
                    i += 2
                }
                c.isSurrogate() -> {
                    out.append('_')
                    i++
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun dropDanglingHighSurrogate(text: String): String =
        if (text.isNotEmpty() && text.last().isHighSurrogate()) text.dropLast(1) else text

    private fun dropLastCodePoint(text: String): String =
        if (text.length >= 2 && text.last().isLowSurrogate() && text[text.length - 2].isHighSurrogate()) {
            text.dropLast(2)
        } else {
            text.dropLast(1)
        }

    /**
     * The file name from a Content-Disposition header, or null if it has none.
     * RFC 5987 filename* wins over the plain token. Both are percent-decoded,
     * and '+' is kept literal (URLDecoder would turn it into a space). A
     * filename* that will not decode falls back to the plain token instead
     * of losing the name entirely.
     */
    fun fromDisposition(contentDisposition: String?): String? {
        if (contentDisposition.isNullOrEmpty()) return null
        // A header far longer than any real one is not scanned whole:
        // the caller falls back to guessing from the address and type.
        if (contentDisposition.length > MAX_DISPOSITION_CHARS) return null
        DISPOSITION_EXTENDED.find(contentDisposition)?.let { match ->
            decode(match.groupValues[1].trim().trim('"'))?.let { return it }
            runCatching {
                Log.w(TAG, "filename* would not decode; trying the plain filename")
            }
        }
        val plain = DISPOSITION_QUOTED.find(contentDisposition)
            ?: DISPOSITION_PLAIN.find(contentDisposition)
        plain?.let { match ->
            val name = match.groupValues[1].trim()
            if (name.isEmpty()) return null
            if (!name.contains('%')) return name
            return decode(name) ?: name
        }
        return null
    }

    private fun decode(value: String): String? =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrNull()

    /** Best file name for a download: Content-Disposition first, then the URL and MIME type. */
    fun fromDownload(url: String?, contentDisposition: String?, mimeType: String?): String {
        val fromHeader = fromDisposition(contentDisposition)?.let(::sanitize)
        if (!fromHeader.isNullOrEmpty()) return fromHeader
        // The platform guesser gets bounded inputs and a guard: an
        // over-long address or header is dropped from the guess (the
        // type still gives an extension), and a throw from the guesser
        // falls back to a plain name instead of failing the save.
        val guessed = runCatching {
            URLUtil.guessFileName(
                url?.takeIf { it.length <= MAX_URL_CHARS },
                contentDisposition?.takeIf { it.length <= MAX_DISPOSITION_CHARS },
                mimeType?.takeIf { it.length <= MAX_MIME_CHARS * 2 },
            )
        }.getOrNull()
        if (!guessed.isNullOrEmpty()) return sanitize(guessed)
        val extension = extensionForMime(mimeType)
        return if (extension != null) "download.$extension" else "download"
    }

    /** The MIME type in the header of a data URL ("data:image/png;base64,..."), or [DEFAULT_MIME]. */
    fun mimeOfDataUrl(dataUrl: String): String {
        // Scan by index, never by copying: trimming or cutting the
        // string at its comma would copy the whole payload (tens of
        // megabytes on a large share) just to read its type. The type
        // token ends at the first ';' or ',' and is short, so only a
        // bounded window after "data:" is ever looked at or copied.
        var start = 0
        while (start < dataUrl.length && dataUrl[start].isWhitespace()) start++
        if (!dataUrl.startsWith("data:", start, ignoreCase = true)) return DEFAULT_MIME
        val tokenStart = start + "data:".length
        val windowEnd = minOf(dataUrl.length, tokenStart + MAX_MIME_CHARS * 2)
        var tokenEnd = tokenStart
        while (tokenEnd < windowEnd && dataUrl[tokenEnd] != ';' && dataUrl[tokenEnd] != ',') {
            tokenEnd++
        }
        if (tokenEnd == windowEnd && windowEnd < dataUrl.length) return DEFAULT_MIME
        val mime = dataUrl.substring(tokenStart, tokenEnd)
            .trim()
            .lowercase(Locale.ROOT)
            .replace(" ", "")
        return if (mime.length <= MAX_MIME_CHARS && MIME_SHAPE.matches(mime)) mime else DEFAULT_MIME
    }

    /**
     * The bare MIME type in [mime] ("Image/PNG; charset=x" -> "image/png"),
     * or null if it names none. Server- and page-supplied types reach
     * intents, MediaStore and the media scanner, none of which want the
     * parameters, capitals or a malformed token: a share type carrying
     * "; charset=..." matches no receiving app, and a type that merely
     * starts with a known one ("text/htmlx") is a different type, not
     * the web page the download guard refuses. Bound the token before
     * copying it: parameters after ';' may run long, but the type
     * itself may not, and a sender-sized string is not trimmed and
     * lowercased whole to learn that.
     */
    fun cleanMime(mime: String?): String? {
        if (mime == null) return null
        val window = mime.substring(0, minOf(mime.length, MAX_MIME_CHARS * 4))
        val semicolon = window.indexOf(';')
        val tokenLength = when {
            semicolon >= 0 -> semicolon
            // No parameter break in the window and more string behind
            // it: the token itself runs past any real type.
            mime.length > window.length -> return null
            else -> window.length
        }
        if (tokenLength > MAX_MIME_CHARS * 2) return null
        val type = window.substring(0, tokenLength)
            .trim().lowercase(Locale.ROOT).replace(" ", "")
        return type.takeIf { it.length <= MAX_MIME_CHARS && MIME_SHAPE.matches(it) }
    }

    /**
     * True when [mime] plainly names something that is not image
     * bytes: a text, audio, video, font, message, model or
     * multipart body, or a JSON, XML or script answer. An image
     * fetch that meets one of those has met a sign-in, error or
     * API answer in place of the picture, and relabelling it
     * image/png would share or save that answer under a picture
     * name. No type, an image type, and the generic binary types
     * real images are sometimes served under
     * (application/octet-stream and kin) are not clearly
     * anything, so they pass and the bytes decide.
     */
    fun isClearlyNotImageMime(mime: String?): Boolean {
        val type = cleanMime(mime) ?: return false
        if (type.startsWith("image/")) return false
        val topLevel = type.substringBefore('/')
        if (topLevel in NON_IMAGE_TOP_LEVELS) return true
        val subtype = type.substringAfter('/')
        return subtype == "json" || subtype.endsWith("+json") ||
            subtype == "xml" || subtype.endsWith("+xml") ||
            subtype == "javascript" || subtype == "ecmascript" ||
            subtype == "x-javascript"
    }

    private val NON_IMAGE_TOP_LEVELS = setOf(
        "text", "audio", "video", "font", "message", "model", "multipart",
    )

    /** File extension (without the dot) for [mime], or null if unknown. */
    fun extensionForMime(mime: String?): String? {
        val type = cleanMime(mime) ?: return null
        val extension = MIME_EXTENSIONS[type]
            ?: runCatching {
                MimeTypeMap.getSingleton().getExtensionFromMimeType(type)
            }.getOrNull()
        return extension?.trim()?.trimStart('.')?.takeIf { isExtension(it) }
    }
}
