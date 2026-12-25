package main
import ("fmt";"net/http")
func main(){ http.HandleFunc("/", func(w http.ResponseWriter, r *http.Request){ w.Header().Set("Content-Type","application/json"); fmt.Println(r.Proto, r.RemoteAddr, r.URL.Path); fmt.Fprintf(w, "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\",\"proto\":\"%s\",\"from\":\"%s\"}}", r.Proto, r.RemoteAddr) }); fmt.Println(http.ListenAndServeTLS("127.0.0.1:47443","c.pem","k.pem",nil)) }
