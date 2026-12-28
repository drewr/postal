;; Copyright (c) Andrew A. Raines
;;
;; Permission is hereby granted, free of charge, to any person
;; obtaining a copy of this software and associated documentation
;; files (the "Software"), to deal in the Software without
;; restriction, including without limitation the rights to use,
;; copy, modify, merge, publish, distribute, sublicense, and/or sell
;; copies of the Software, and to permit persons to whom the
;; Software is furnished to do so, subject to the following
;; conditions:
;;
;; The above copyright notice and this permission notice shall be
;; included in all copies or substantial portions of the Software.
;;
;; THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
;; EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
;; OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
;; NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT
;; HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
;; WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
;; FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR
;; OTHER DEALINGS IN THE SOFTWARE.

(ns postal.message
  (:use [clojure.set :only [difference]]
        [clojure.java.io :only [as-url as-file]]
        [postal.date :only [make-date]]
        [postal.support :only [do-when make-props message-id user-agent]])
  (:import [java.util UUID]
           [java.net MalformedURLException]
           [jakarta.activation DataHandler]
           [jakarta.mail Message Message$RecipientType PasswordAuthentication Session]
           [jakarta.mail.internet InternetAddress MimeMessage]
           [jakarta.mail.util ByteArrayDataSource]))

(def default-charset "utf-8")

(defn- ^String no-crlf
  "Reject a CR or LF in a value bound to a mail header. Such characters let an
  attacker inject additional headers (CWE-93). Returns the value unchanged when
  safe (or not a string)."
  [s what]
  (when (and (string? s) (re-find #"[\r\n]" s))
    (throw (ex-info (str "postal: refusing to build message; " what
                         " contains a CR/LF (possible header injection)")
                    {:field what})))
  s)

(declare make-jmessage)

(defn recipients [msg]
  (let [^jakarta.mail.Message jmsg (make-jmessage msg)]
    (map str (.getAllRecipients jmsg))))

(defn sender [msg]
  (or (:sender msg) (:from msg)))

(defn make-address
  ([addr ^String charset]
   (if (instance? InternetAddress addr)
     addr
     (do
       (no-crlf addr "address")
       (when-let [^InternetAddress a (try (InternetAddress. addr)
                                          (catch Exception _))]
         (InternetAddress. (.getAddress a)
                           (.getPersonal a)
                           charset)))))
  ([^String addr ^String name-str ^String charset]
   (no-crlf addr "address")
   (no-crlf name-str "address name")
   (try (InternetAddress. addr name-str charset)
        (catch Exception _))))

(defn make-addresses [addresses charset]
  (if (string? addresses)
    (recur [addresses] charset)
    (into-array InternetAddress (map #(make-address % charset)
                                     addresses))))

(defn- ^java.net.URL make-url [x]
  (try (as-url x)
       (catch MalformedURLException e
         (as-url (as-file x)))))

(defn ^String message->str [msg]
  (with-open [out (java.io.ByteArrayOutputStream.)]
    (let [^jakarta.mail.Message jmsg (if (instance? MimeMessage msg)
                                     msg (make-jmessage msg))]
      (.writeTo jmsg out)
      (str out))))

(defn add-recipient! [jmsg rtype addr charset]
  (if-let [addr (make-address addr charset)]
    (doto ^jakarta.mail.Message jmsg
      (.addRecipient rtype addr))
    jmsg))

(defn add-recipients! [jmsg rtype addrs charset]
  (when addrs
    (cond
      (sequential? addrs)
      (doseq [addr addrs]
        (add-recipient! jmsg rtype addr charset)))
    :otherwise
    (add-recipient! jmsg rtype addrs charset))
  jmsg)

(declare eval-bodypart eval-multipart)

(defprotocol PartEval (eval-part [part]))

(extend-protocol PartEval
  clojure.lang.IPersistentMap
  (eval-part [part] (eval-bodypart part))
  clojure.lang.IPersistentCollection
  (eval-part [part]
    (doto (jakarta.mail.internet.MimeBodyPart.)
      (.setContent (eval-multipart part)))))

(defn- encode-filename [filename]
  (. jakarta.mail.internet.MimeUtility encodeText filename "UTF-8" nil))

(defprotocol MimeBodyPart
  (^jakarta.mail.internet.MimeBodyPart mime-body-part [content part]))

(extend-protocol MimeBodyPart
  (class (make-array Byte/TYPE 0))
  (mime-body-part [content {:keys [content-type]}]
    (let [src (ByteArrayDataSource. ^bytes content ^String content-type)]
      (doto (jakarta.mail.internet.MimeBodyPart.)
        (.setDataHandler (DataHandler. src)))))
  Object
  (mime-body-part [content _]
    (let [url (make-url content)]
      (doto (jakarta.mail.internet.MimeBodyPart.)
        (.setDataHandler (DataHandler. url))
        (.setFileName (-> (re-find #"[^/]+$" (.getPath url))
                          encode-filename))))))

(defn eval-bodypart [part]
  (condp (fn [test type] (some #(= % type) test)) (:type part)
    [:inline :attachment]
    (doto (mime-body-part (:content part) part)
      (.setDisposition (name (:type part)))
      (cond-> (:content-type part)
              (.setHeader "Content-Type" (no-crlf (:content-type part) "part content-type")))
      (cond-> (:content-id part)
              (.setContentID (str "<" (no-crlf (:content-id part) "part content-id") ">")))
      (cond-> (:file-name part)
              (.setFileName (encode-filename (no-crlf (:file-name part) "part file-name"))))
      (cond-> (:description part)
              (.setDescription (no-crlf (:description part) "part description"))))
    (doto (jakarta.mail.internet.MimeBodyPart.)
      (.setContent (:content part) (:type part))
      (cond-> (:file-name part)
        (.setFileName (encode-filename (no-crlf (:file-name part) "part file-name"))))
      (cond-> (:description part)
        (.setDescription (no-crlf (:description part) "part description"))))))

(defn eval-multipart [parts]
  (let [;; multiparts can have a number of different types: mixed,
        ;; alternative, encrypted...
        ;; The caller can use the first two entries to specify a type.
        ;; If no type is given, we default to "mixed" (for attachments etc.)
        [^String multiPartType, parts] (if (keyword? (first parts))
                                         [(name (first parts)) (rest parts)]
                                         ["mixed" parts])
        mp (jakarta.mail.internet.MimeMultipart. multiPartType)]
    (doseq [part parts]
      (.addBodyPart mp (eval-part part)))
    mp))

(defn add-multipart! [^jakarta.mail.Message jmsg parts]
  (.setContent jmsg (eval-multipart parts)))

(defn add-extra! [^jakarta.mail.Message jmsg msgrest]
  (doseq [[n v] msgrest]
    (let [hname (if (keyword? n) (name n) n)]
      (.addHeader jmsg (no-crlf hname "header name") (no-crlf v "header value"))))
  jmsg)

(defn add-body! [^jakarta.mail.Message jmsg body charset]
  (if (string? body)
    (if (instance? MimeMessage jmsg)
      (doto ^MimeMessage jmsg (.setText body charset))
      (doto jmsg (.setText body)))
    (doto jmsg (add-multipart! body))))

(defn make-auth [user pass]
  (proxy [jakarta.mail.Authenticator] []
    (getPasswordAuthentication [] (PasswordAuthentication. user pass))))

(defn make-jmessage
  ([msg]
   (let [{:keys [sender from]} msg
         {:keys [user pass]} (meta msg)
         props (make-props (or sender from) (meta msg))
         session (or (:session (meta msg))
                     (if user
                       (Session/getInstance props (make-auth user pass))
                       (Session/getInstance props)))]
     (make-jmessage msg session)))
  ([msg session]
   (let [standard [:from :reply-to :to :cc :bcc :charset
                   :date :subject :body :message-id
                   :user-agent :sender]
         charset (or (:charset msg) default-charset)
         from-address (let [{:keys [from sender]} msg]
                        ^InternetAddress
                        (make-address (or from sender) charset))
         jmsg (proxy [MimeMessage] [^Session session]
                (updateMessageID []
                  (.setHeader
                   ^MimeMessage this
                   "Message-ID" (no-crlf ((:message-id msg message-id)) "message-id"))))]
     (doto ^MimeMessage jmsg
       (add-recipients! Message$RecipientType/TO (:to msg) charset)
       (add-recipients! Message$RecipientType/CC (:cc msg) charset)
       (add-recipients! Message$RecipientType/BCC (:bcc msg) charset)
       (cond-> from-address
         (.setFrom from-address))
       (.setReplyTo (when-let [reply-to (:reply-to msg)]
                      (make-addresses reply-to charset)))
       (.setSubject (no-crlf (:subject msg) "subject") ^String charset)
       (.setSentDate (or (:date msg) (make-date)))
       (.addHeader "User-Agent" (no-crlf (:user-agent msg (user-agent)) "user-agent"))
       (add-extra! (apply dissoc msg standard))
       (add-body! (:body msg) charset)
       (.saveChanges)))))

(defn make-fixture [from to & {:keys [tag]}]
  (let [uuid (str (UUID/randomUUID))
        tag (or tag "[POSTAL]")]
    {:from from
     :to to
     :subject (format "%s Test -- %s" tag uuid)
     :body (format "Test %s" uuid)}))
