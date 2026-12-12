Option Explicit
' MALLA-SOS Central: doble clic y listo. Arranca el servidor sin ventana negra y abre el panel.
Dim sh, fso, dir, i, ok, rc
Set sh = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
dir = fso.GetParentFolderName(WScript.ScriptFullName)
sh.CurrentDirectory = dir

Function PuertoAbierto()
  Dim h
  On Error Resume Next
  Set h = CreateObject("MSXML2.ServerXMLHTTP.6.0")
  h.setTimeouts 500, 500, 1500, 1500
  h.open "GET", "http://localhost:8080/", False
  h.send
  PuertoAbierto = (Err.Number = 0 And h.status = 200)
  Err.Clear
End Function

If PuertoAbierto() Then
  sh.Run "http://localhost:8080"
  WScript.Quit 0
End If

rc = sh.Run("cmd /c node --version >nul 2>&1", 0, True)
If rc <> 0 Then
  MsgBox "No se encontro Node.js. Instala Node.js 20 o superior (nodejs.org) y vuelve a abrir.", 48, "MALLA-SOS Central"
  WScript.Quit 1
End If

If Not fso.FolderExists(dir & "\node_modules") Then
  MsgBox "Primera vez: se instalaran las dependencias (necesita internet, 1 a 2 minutos). Pulsa Aceptar y espera: el panel se abrira solo.", 64, "MALLA-SOS Central"
End If

sh.Run "cmd /c """ & dir & "\iniciar-oculto.bat""", 0, False

ok = False
For i = 1 To 150
  If PuertoAbierto() Then
    ok = True
    Exit For
  End If
  WScript.Sleep 1000
Next

If ok Then
  sh.Run "http://localhost:8080"
Else
  MsgBox "El panel no arranco. Mira el detalle en dashboard-sos\datos\servidor.log", 48, "MALLA-SOS Central"
End If
