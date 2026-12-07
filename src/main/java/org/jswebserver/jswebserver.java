package org.jswebserver;

import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.InvalidPathException;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;

@WebServlet("/*")
public class jswebserver extends HttpServlet {

  // webapps is resolved once to an absolute, normalized path. Every requested file is checked
  // against it below, so a URL like "/default/../../../../etc/passwd" can never escape webapps.
  private static final Path WEBAPPS_ROOT = new File("webapps").getAbsoluteFile().toPath().normalize();

  // One GraalVM engine for the whole server's lifetime.
  // Each request gets its own fresh Context for isolation.
  // Contexts are not safe for concurrent use, and sharing them between requests
  // would also allow JavaScript state to leak between requests/users.
  // Sharing the Engine allows its code and compilation caches to be reused.
  private Engine polyglotEngine;

  // Cache JavaScript Source objects to avoid reading and rebuilding the same source for every request.
  // Each cached Source can be reused by different Contexts built from the shared Engine.
  private final ConcurrentMap<Path, CachedSource> sourceCache = new ConcurrentHashMap<>();


  // Stores the Source object and the file attributes used to determine whether the source has changed.
  private static class CachedSource {

    private final Source source;
    private final BasicFileAttributes attributes;

    private CachedSource(Source source, BasicFileAttributes attributes) {
      this.source = source;
      this.attributes = attributes;
    }


    private boolean matches(BasicFileAttributes currentAttributes) {
      return attributes.lastModifiedTime().equals(currentAttributes.lastModifiedTime()) &&
             attributes.size() == currentAttributes.size() &&
             Objects.equals(attributes.fileKey(), currentAttributes.fileKey());
    }

  }



  @Override
  public void init() throws ServletException {
    // Create one shared JavaScript Engine for all requests.
    // engine.WarnInterpreterOnly=false suppresses the "interpreter only" warning on a non-GraalVM JDK
    polyglotEngine = Engine.newBuilder("js").option("engine.WarnInterpreterOnly", "false").build();
  }



  @Override
  public void destroy() {
    sourceCache.clear();
    if (polyglotEngine != null) polyglotEngine.close();
  }



  @Override
  protected void service(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
    resp.setContentType("text/html; charset=UTF-8"); // default, overridden below for static files and downloads
    super.service(req, resp);
  }



  @Override
  protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
    String path = req.getRequestURI().substring(req.getContextPath().length()); // e.g. "/default/client/html/welcome.html"

    if (path.isEmpty() || path.equals("/")) { 
      resp.getWriter().write(welcomePage()); 
      return; 
    }

    File file = resolveFile(path, resp);
    if( file == null ) return; // resolveFile() already sent the 404

    if (path.contains("/client/")) { 
      serveStaticFile(file, resp); 
      return; 
    }

    handleDynamicRequest(path, req, resp);
  }



  @Override
  protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
    String path = req.getRequestURI().substring(req.getContextPath().length());

    File file = resolveFile(path, resp);
    if( file == null ) return; // resolveFile() already sent the 404

    if (path.contains("/client/")) { 
      serveStaticFile(file, resp); 
      return; 
    }

    handleDynamicRequest(path, req, resp);
  }



//########################################################################
  //# Request routing helpers
  //########################################################################

  /** Resolves the requested path to a file under webapps and blocks any attempt to escape that
   *  directory (e.g. "../../etc/passwd"). Sends a 404 and returns null if the file doesn't exist,
   *  is a directory, or resolves outside webapps. */
  private File resolveFile(String path, HttpServletResponse resp) throws IOException {
    try {
      Path resolved = WEBAPPS_ROOT.resolve("." + path).normalize(); // "." + path keeps it relative to WEBAPPS_ROOT
      File file = resolved.toFile();
      if( resolved.startsWith(WEBAPPS_ROOT) && file.isFile() ) return file;
    } catch( InvalidPathException e ) {
      // Invalid filesystem paths are treated as not found.
    }
    resp.setStatus(HttpServletResponse.SC_NOT_FOUND);
    resp.setContentType("text/html");
    resp.getWriter().write( "<html><body><h1>404 Not Found</h1>" +
                            "<p>Resource not found: " + path + 
                            "<p><a href='javascript:history.back()'>Go Back</a></p>" +
                            "<br>jswebserver</p></body></html>");
    return null;
  }



  /** Streams a static file under .../client/ (html, css, js, images, etc) as-is. */
  private void serveStaticFile(File file, HttpServletResponse resp) throws IOException {
    String contentType = Files.probeContentType(file.toPath()); // can be null for unknown/uncommon extensions
    resp.setContentType(contentType != null ? contentType : "application/octet-stream");
    resp.setContentLengthLong(file.length());
    try( FileInputStream fis = new FileInputStream(file); OutputStream os = resp.getOutputStream() ) { fis.transferTo(os); }
  }



  /** Builds "webapps/<path>&param=value&..." from the request parameters, then dispatches to the
   *  .jss page runner or the file-download runner depending on the URL. Shared by GET and POST. */

  private void handleDynamicRequest(String path, HttpServletRequest req, HttpServletResponse resp) throws IOException {
    StringBuilder webPageParams = new StringBuilder("webapps").append(path);
    for( Map.Entry<String, String[]> param : req.getParameterMap().entrySet() ) {
      for( String value : param.getValue() ) { 
        webPageParams.append('&').append(param.getKey()).append('=').append(value); 
      } // same param name can repeat: key=[v1, v2]
    }

    HttpSession session = req.getSession();
    if( path.contains("/download/") ) { 
      downloadFile( webPageParams.toString(), req, resp, session ); 
    } else { 
      getPageResponse( webPageParams.toString(), req, resp, session ); 
    }
  }



  private String welcomePage() {
    return "<html><head><meta charset=\"UTF-8\"><title>jswebserver: a small web framework for JavaScript</title></head>" +
           "<body><h1>Welcome to JsWebServer. Check the readme on the project files.</h1>" +
           "<h1>If you have the default webapp, you may click <a href=/default/client/html/myform.html target=\"blank\">here</a></h1>" +
           "</body></html>";
  }



//########################################################################
  //# Methods used by routes and actions
  //########################################################################

  /** Runs the requested .jss file and writes its return value as the HTTP response body. Serves both GET and POST. */
  protected void getPageResponse( String webPageParams, HttpServletRequest req, HttpServletResponse resp, HttpSession session ) throws IOException {
    resp.getWriter().write( runJsFile(webPageParams, req, resp, session) );
  }



  /** Runs the requested .jss file, which must return the path of the file to send, then streams
   *  that file back to the browser as an attachment. Serves both GET and POST. */
  protected void downloadFile( String webPageParams, HttpServletRequest req, HttpServletResponse resp, HttpSession session ) throws IOException {
    String downloadFileName = runJsFile( webPageParams, req, resp, session );
    String fileName = downloadFileName.substring( downloadFileName.lastIndexOf('/') + 1 );

    resp.setContentType("application/octet-stream");
    resp.setHeader("Content-Disposition", "attachment; filename=\"" + fileName + "\"");

    try( FileInputStream fis = new FileInputStream(downloadFileName); OutputStream os = resp.getOutputStream() ) { fis.transferTo(os); }
  }



  /** Returns a cached JavaScript Source object. If the file has changed, a new Source is created
   *  and replaces the previous cached version. */
  private Source getJsSource( String jsServerFile ) throws IOException {
    Path filePath = Path.of(jsServerFile).toAbsolutePath().normalize();

    CachedSource cachedSource = sourceCache.compute(filePath, (path, cached) -> {
      try {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);

        if (cached != null && cached.matches(attributes)) return cached;

        Source source = Source.newBuilder("js", path.toFile()).cached(true).build();

        // Check the file again in case it was modified while the Source was being created.
        BasicFileAttributes currentAttributes = Files.readAttributes(path, BasicFileAttributes.class);

        if (!attributes.lastModifiedTime().equals(currentAttributes.lastModifiedTime()) ||
            attributes.size() != currentAttributes.size() ||
            !Objects.equals(attributes.fileKey(), currentAttributes.fileKey())) {
          throw new IOException("JavaScript source changed while loading: " + path);
        }

        return new CachedSource(source, currentAttributes);

      } catch (IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    });

    return cachedSource.source;
  }



  /** Creates a fresh polyglot context from the shared engine (contexts are not thread-safe and must
   *  not be shared across requests, so each request gets its own and it's closed in a try-with-resources
   *  to avoid leaking native GraalVM resources), exposes request/response/session/webPageParams to
   *  JavaScript, then evaluates the cached .jss file. */
  private String runJsFile( String webPageParams, HttpServletRequest req, HttpServletResponse resp, HttpSession session ) throws IOException {
    String jsServerFile = webPageParams.split("&")[0]; // path and filename of the .jss file to execute

    // Get the cached Source before creating the Context.loading the source fails?, no context needed
    Source source = getJsSource(jsServerFile);

    try (Context jsContext = Context.newBuilder("js")
                        .engine(polyglotEngine)
                        .allowAllAccess(true)
                        .build()) {

      var bindings = jsContext.getBindings("js");

      bindings.putMember("webPageParams", webPageParams);
      bindings.putMember("session", session);
      bindings.putMember("response", resp);
      bindings.putMember("request", req);

      return jsContext.eval(source).toString();
    }
  }

}

