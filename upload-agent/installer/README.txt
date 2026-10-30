HyperQ Upload Agent

INSTALL
1. Extract the whole ZIP to a folder. Do not run the files from inside the ZIP.
2. Double-click install.cmd and choose Yes when Windows asks for administrator approval.
3. The settings page opens at http://localhost:9001. Enter the service address, organization ID,
   organization name, API token, and the folders to watch. Click Test connection, then Save.

The agent runs as the Windows service "HyperQ Upload Agent", starts with Windows, and restarts
itself after a failure. It uploads recording XMLs (zipped with their waveform files) and source
PDFs that were saved today and are named like 周海宁-20260930-103307-45岁-男.XML or
周海宁-20260930-103307-男-45岁.XML. Matching XML and PDF files must use the same
complete filename stem, including age/gender order.
Program: C:\Program Files\HyperQ Upload Agent
Data:    C:\ProgramData\HyperQUploadAgent (settings, token, upload history, agent.log)

The service cannot see mapped drive letters such as Z:. Watch local folders or UNC paths
(\\server\share\folder) that the computer account can read.

UPGRADE
Extract the new ZIP and double-click its install.cmd. The service is stopped, its program is
replaced, and it is started again. Settings and upload history are kept.

UNINSTALL
Use Settings > Apps > HyperQ Upload Agent, or double-click uninstall.cmd. The data folder is kept
for a later installation. To delete it as well, run in PowerShell from this folder:
    .\uninstall.ps1 -RemoveData

OPTIONS
For a different program or data folder, or to open the settings page to other computers, run
install.ps1 from PowerShell, for example:
    powershell -ExecutionPolicy Bypass -File .\install.ps1 -InstallDir "D:\HyperQ\Agent" -DataDir "D:\HyperQ\AgentData"
    powershell -ExecutionPolicy Bypass -File .\install.ps1 -Listen 0.0.0.0:9001
The settings page has no login: -Listen 0.0.0.0:9001 lets anyone on the network change it, so use
it only on a trusted network. These options apply to new installations; uninstall first to change
them (settings and history are kept).


HyperQ 自动上传程序

安装
1. 将整个 ZIP 解压到一个文件夹，不要直接在 ZIP 内运行。
2. 双击 install.cmd，在 Windows 请求管理员权限时选择“是”。
3. 浏览器会打开设置页面 http://localhost:9001。填写服务地址、机构 ID、机构名称、API 令牌
   和要监视的文件夹，点击“测试连接”，然后点击“保存”。

程序以 Windows 服务“HyperQ Upload Agent”运行，随 Windows 自动启动，出错后自动重启。
它会上传当天保存、文件名格式如 周海宁-20260930-103307-45岁-男.XML 或
周海宁-20260930-103307-男-45岁.XML 的心电 XML（连同波形文件打包为 ZIP）和原始 PDF。
配对的 XML 和 PDF 文件主干必须完全相同，包括年龄和性别的顺序。
程序目录：C:\Program Files\HyperQ Upload Agent
数据目录：C:\ProgramData\HyperQUploadAgent（设置、令牌、上传记录和 agent.log）

服务无法使用 Z: 等映射的网络驱动器盘符，请监视本地文件夹，或本机账户可读取的 UNC 路径
（\\server\share\folder）。

升级
解压新的 ZIP，双击其中的 install.cmd。程序会停止服务、替换程序并重新启动，设置和上传记录保持不变。

卸载
在“设置 > 应用”中卸载 HyperQ Upload Agent，或双击 uninstall.cmd。数据目录会保留，以便重新安装后
继续使用。如需一并删除，请在此文件夹中打开 PowerShell 运行：
    .\uninstall.ps1 -RemoveData
