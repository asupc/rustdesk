import 'package:flutter/material.dart';
import 'package:get/get.dart';
import '../common/widgets/login.dart';
import '../common.dart';
import 'package:flutter_hbb/desktop/pages/desktop_setting_page.dart';

class WebSettingsPage extends StatelessWidget {
  const WebSettingsPage({Key? key}) : super(key: key);

  @override
  Widget build(BuildContext context) {
    return Obx(() => Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        if (gFFI.userModel.userName.value.isNotEmpty)
          IconButton(
            tooltip: '修改登录密码',
            icon: const Icon(Icons.lock_outline),
            onPressed: changeAccountPasswordDialog,
          ),
        _buildDesktopButton(context),
      ],
    ));
  }

  Widget _buildDesktopButton(BuildContext context) {
    return IconButton(
      icon: const Icon(Icons.more_vert),
      onPressed: () {
        Navigator.push(
          context,
          MaterialPageRoute(
            builder: (BuildContext context) =>
                DesktopSettingPage(initialTabkey: SettingsTabKey.general),
          ),
        );
      },
    );
  }
}
