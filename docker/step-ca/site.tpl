{
  "subject": {"commonName": {{ toJson .Subject.CommonName }}},
  "uris": [{{ toJson (printf "spiffe://site-sync/site/%s" .Subject.CommonName) }}],
  "keyUsage": ["digitalSignature"],
  "extKeyUsage": ["clientAuth"]
}
